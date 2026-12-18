import unittest
import plan_i_gpu as g
import plan_i_campaign as c
import plan_i_continuous as cont
import rust_feed_benchmark as r

class GpuProofTests(unittest.TestCase):
    def variant(self,**flags):
        return dict(mapBackend="GLES",towerBackend="GLES",**flags)
    def owner(self,role,**changes):
        x=dict.fromkeys((*g.SUM,*g.MAX),0)
        x.update(role=role,host="TEXTURE",swaps=10,drawCalls=10)
        x.update(changes)
        return x
    def parse(self,v,owners,scope="BOTH",changes=None):
        a={k:r.truth(v.get(f)) for f,k in g.FLAGS.items()}
        a["fineTower"]=r.truth(v.get("fineTower") and scope in ("TOWER","BOTH"))
        a.update({k:str(sum(x[f] for x in owners)) for f,k in g.SUM.items()})
        a.update({k:str(max((x[f] for x in owners),default=0)) for f,k in g.MAX.items()})
        a.update(changes or {})
        lines=["PLAN_I_GPU_OWNER "+" ".join(f"{k}={val}" for k,val in x.items()) for x in owners]
        return g.parse(lines,a,v,scope)
    def test_aggregate_cannot_hide_second_owner_fallback(self):
        v=self.variant(atlas=True,instancing=True)
        a=self.owner("map",atlas=10,instances=10)
        b=self.owner("tower",atlas=0,atlasFallback=10)
        proof=self.parse(v,[a,b])
        self.assertEqual(["tower:ATLAS_PARTIAL","tower:INSTANCING_PARTIAL"],proof["issues"])
        with self.assertRaises(ValueError):self.parse(v,[a,b],changes={"atlasFrames":"20"})
        with self.assertRaises(ValueError):self.parse(v,[a])
    def test_off_flags_and_present_qualification(self):
        v=self.variant()
        a=self.owner("map",damage=1)
        with self.assertRaises(ValueError):self.parse(v,[a],scope="MAP")
        a=self.owner("map",presentSupported=1,presentRequested=1,presentCompleted=1)
        with self.assertRaises(ValueError):self.parse(v,[a],scope="MAP")
        a["host"]="RAW_SURFACE"
        proof=self.parse(self.variant(raw=True),[a],scope="MAP")
        self.assertEqual("EGL_CLEAR_HUD_TIMESTAMP_NOT_VIDEO_SCANOUT",proof["owners"][0]["hud_present_qualification"])
    def test_priority_features_have_exact_same_session_controls(self):
        jobs=c.extended_inventory()
        shared=g.same_session_pairs(cont.sessions(jobs))
        edges=0
        for p in r.PROOF_PROFILES:
            for fps in (25,50):
                for scope in ("MAP","TOWER","BOTH"):
                    for flag,off,on in g.contrasts(scope):
                        a,b=(g.effective(r.ALL_VARIANTS[x],scope) for x in (off,on))
                        self.assertEqual([flag],[k for k in a if a[k]!=b[k]])
                        self.assertFalse(a[flag]);self.assertTrue(b[flag])
                        self.assertIn(((p,"sd576",fps,1),scope,off,on),shared)
                        edges+=1
        self.assertEqual(696,edges)

    def liveness(self,variant,scope,stages,owners=None,host_frames=0,swaps=0,raw=0,alter=None):
        v=r.ALL_VARIANTS[variant]
        a=dict(rawViews=str(raw),frames=str(host_frames),overlaySwaps=str(swaps),livenessSchema="2")
        marker=dict(scope=scope,variant=variant,foreground=v.get("foreground","FULL"),
            rawOwners=str(raw),hostFrames=str(host_frames),swaps=str(swaps),
            qualification="PER_PANEL_PHASE_TRACE_NOT_SCANOUT")
        marker.update(alter or {})
        lines=["PLAN_I_LIVENESS_V2 "+" ".join(f"{k}={x}" for k,x in marker.items())]
        trace={"stages":[dict(owner=k,phase="1x",summary=dict(count=str(n),changed=str(ch),objects=str(obj)))
                         for k,n,ch,obj in stages]}
        return g.phase_liveness(lines,a,v,scope,trace,{"owners":owners or []},("1x",))

    def test_static_and_sample_only_do_not_need_host_animation(self):
        result=self.liveness("plan_map_static","MAP",[("track-static-displaylist",2,2,4),("track-event-displaylist",9,9,27)])
        self.assertEqual([],result["issues"])
        self.assertEqual("INTENTIONAL_STATIC_RETAINED_RECORD",result["panels"][0]["kind"])
        self.assertEqual(0,result["host_frames"])
        with self.assertRaises(ValueError):
            self.liveness("plan_map_static","MAP",[("track-car-flag-draw",10,10,220)])
        result=self.liveness("plan_map_sample","MAP",[("track-car-flag-draw",50,0,1100)])
        self.assertEqual("SAMPLING_ONLY_NO_FOREGROUND_DRAW",result["panels"][0]["kind"])
        self.assertEqual([],result["issues"])
        with self.assertRaises(ValueError):
            self.liveness("plan_map_sample","MAP",[("track-car-flag-draw",50,1,1100)])

    def test_raw_repeat_and_stress_phase_proof_not_lifetime_counters(self):
        owner=dict(role="track",host="RAW_SURFACE")
        a=self.liveness("engine_raw_markers","MAP",[("track-gl-swap",87,87,3828)],owners=[owner],swaps=89,raw=1)
        self.assertEqual([],a["issues"])
        self.assertEqual("RAW_SURFACE_SUBMISSION",a["panels"][0]["kind"])
        self.assertEqual(87,a["panels"][0]["count"])
        b=self.liveness("engine_raw_markers","MAP",[],owners=[owner],swaps=89,raw=1)
        self.assertIn("INSUFFICIENT_PHASE_ACTIVITY:map:1x",b["issues"])
        with self.assertRaises(ValueError):
            self.liveness("engine_raw_markers","MAP",[],owners=[],swaps=89,raw=1)

    def test_mixed_panel_does_not_hide_stalled_tower(self):
        a=self.liveness("plan_pair_raw_compose","BOTH",[("track-gl-swap",25,25,1000)],
            owners=[dict(role="track",host="RAW_SURFACE")],swaps=25,raw=1)
        self.assertEqual(["INSUFFICIENT_PHASE_ACTIVITY:tower:1x"],a["issues"])
        b=self.liveness("plan_pair_raw_compose","BOTH",[("track-gl-swap",25,25,1000),("tv-tower-row-draw",20,20,1000)],
            owners=[dict(role="track",host="RAW_SURFACE")],swaps=25,raw=1)
        self.assertEqual([],b["issues"])

    def test_liveness_marker_integrity_and_legacy_raw_compatibility(self):
        v=r.ALL_VARIANTS["compose"]
        self.assertIsNone(g.phase_liveness([],{},v,"MAP",{},{"owners":[]},("1x",)))
        with self.assertRaises(ValueError):
            g.phase_liveness([],{"livenessSchema":"2"},v,"MAP",{},{"owners":[]},("1x",))
        with self.assertRaises(ValueError):
            self.liveness("compose","MAP",[("track-car-flag-draw",20,20,400)],alter={"hostFrames":"10"})

    def test_every_variant_and_supported_scope_has_an_explicit_liveness_policy(self):
        roles={"TRACK":"track","EDGE":"edge","PIT":"pit"}
        for name,v in r.ALL_VARIANTS.items():
            for scope in v["scopes"]:
                stages=[];owners=[]
                panels=[]
                if v.get("combinedRaw") and scope=="BOTH":
                    panels=[("combined","combined-full-raw","GLES")]
                else:
                    if scope in ("MAP","BOTH"):panels.append(("map",roles[v.get("map","TRACK")],v["mapBackend"]))
                    if scope in ("TOWER","BOTH"):panels.append(("tower","tower",v["towerBackend"]))
                for panel,role,backend in panels:
                    if panel=="map" and v.get("foreground")=="STATIC_ONLY":
                        stages.append((role+"-static-displaylist",2,2,4))
                    elif panel=="map" and v.get("foreground")=="SAMPLE_ONLY":
                        stages.append((role+"-car-flag-draw",20,0,400))
                    elif backend=="GLES":
                        gpu_role=role+"-full-raw" if v.get("fullRaw") and panel!="combined" else role
                        owners.append(dict(role=gpu_role,host="RAW_SURFACE" if v.get("raw") else "TEXTURE"))
                        stages.append((gpu_role+"-gl-swap",20,20,400))
                    elif backend=="NATIVE":stages.append((role+"-native-record-replay",20,20,400))
                    elif panel=="tower":stages.append(("tv-tower-row-draw",20,20,400))
                    else:stages.append((role+"-car-flag-draw" if role!="pit" else "pit-circle-vehicles",20,20,400))
                with self.subTest(name=name,scope=scope):
                    a=self.liveness(name,scope,stages,owners=owners,swaps=20*len(owners),raw=sum(o["host"]=="RAW_SURFACE" for o in owners))
                    self.assertEqual([],a["issues"])
                    self.assertEqual(len(panels),len(a["panels"]))
