package app.grandvisor.scene

import org.junit.Assert.*
import org.junit.Test

class BakedSupplementalRevisionsTest {
    @Test fun supplementalOwnersCannotSubstituteForRequiredMap(){
        val tree=BakedViewerRevisions();val bad=Any()
        tree.configure(listOf(640,480),setOf("map"))
        tree.addSupplemental(bad,"map"){1}
        tree.recorded()
        assertNull(tree.revision())
        tree.remove(bad,true)
        val map=Any();val caption=Any()
        var cap:Long?=2
        tree.add(map,"map"){1}
        tree.addSupplemental(caption,"captions"){cap}
        tree.recorded()
        val initial=tree.revision()
        assertNotNull(initial)
        cap=3
        assertNull(tree.revision())
        tree.recorded()
        assertNotEquals(initial,tree.revision())
        cap=null
        tree.recorded()
        assertNull(tree.revision())
        tree.remove(caption,true)
        tree.recorded()
        assertNotNull(tree.revision())
    }
    @Test fun duplicateAndFailingOwnerCannotCertify(){
        val tree=BakedViewerRevisions()
        tree.configure(listOf(1),emptySet())
        val a=Any();val b=Any()
        tree.addSupplemental(a,"badge"){2}
        tree.addSupplemental(b,"badge"){3}
        tree.recorded();assertNull(tree.revision())
        tree.remove(b,true)
        tree.recorded();assertNotNull(tree.revision())
        tree.addSupplemental(b,"caption"){error("retired source")}
        tree.recorded();assertNull(tree.revision())
    }

    @Test fun incompleteRealPlanePreventsFreshCaptureButUnknownDoesNot(){
        val tree=BakedViewerRevisions()
        tree.configure(listOf(1),setOf("map"))
        val map=Any()
        var ready=false
        var revision:Long?=null
        tree.addFrameOwner(map,"map",{revision},{ready})
        tree.recorded()
        assertFalse(tree.captureReady())
        assertNull(tree.revision())
        ready=true;revision=1L
        tree.childChanged();tree.recorded()
        assertTrue(tree.captureReady());assertNotNull(tree.revision())
        val unknown=Any()
        tree.add(unknown,null){null}
        tree.recorded()
        assertTrue(tree.captureReady());assertNull(tree.revision())
        tree.remove(unknown,true);tree.recorded()
        assertNotNull(tree.revision())
    }
    @Test fun asynchronousSeekMustNotCertifyOldTowerOrFreshCapture(){
        val tree=BakedViewerRevisions()
        tree.configure(listOf(640,400),setOf("tower"))
        val tower=Any();val epochOwner=Any()
        var requested=1L;var sampled=1L
        tree.addFrameOwner(tower,"tower",{1L},{true})
        tree.addSupplementalFrameOwner(epochOwner,"tower-sample-epoch",{sampled.takeIf{it==requested}},{sampled==requested})
        tree.recorded()
        val initial=tree.revision();assertNotNull(initial)
        requested=2L
        assertFalse(tree.captureReady());assertNull(tree.revision())
        // A new root recording alone cannot certify asynchronous old rows.
        tree.configure(listOf(640,400,requested),setOf("tower"));tree.recorded()
        assertFalse(tree.captureReady());assertNull(tree.revision())
        sampled=requested;tree.childChanged()
        assertFalse(tree.captureReady());assertNull(tree.revision())
        tree.recorded();assertTrue(tree.captureReady());assertNotEquals(initial,tree.revision())
    }
    @Test fun staticTopologyNeverCachesLiveExternalPictureEvidence(){
        val tree=BakedViewerRevisions()
        tree.configure(listOf(640,400),emptySet())
        val owner=BakedVisualOwner(tree::childChanged)
        var external=1L
        tree.addSupplemental(owner,"live-leaf",owner::revision,owner::diagnostic)
        owner.configure(listOf("static"),emptyMap()){listOf(external)}
        owner.geometry=listOf(0f,0f,10f,0f,0f,10f,10f,10f,0f,0f,10f,10f)
        owner.draw{}
        tree.recorded()
        assertNotNull(tree.revision())
        external=2L
        assertNull("Live content must still be compared on every certification",tree.revision())
        owner.draw{}
        tree.recorded()
        assertNotNull(tree.revision())
    }

    @Test fun transformedOwnerMustDrawAgainBeforeRootCanCertify(){
        val tree=BakedViewerRevisions()
        tree.configure(listOf(640,400),emptySet())
        val owner=BakedVisualOwner(tree::childChanged)
        tree.addSupplemental(owner,"transformed-leaf",owner::revision,owner::diagnostic)
        fun geometry(x:Float)=listOf(x,0f,x+20f,0f,x,10f,20f,10f,x,0f,x+20f,10f)
        owner.configure(listOf("initial"),emptyMap()){emptyList()}
        owner.geometry=geometry(0f)
        owner.draw{}
        tree.recorded()
        val initial=tree.revision()
        assertNotNull(initial)
        owner.geometry=geometry(2f)
        tree.recorded()
        assertNull(tree.revision())
        assertEquals("awaiting-owner-draw",owner.diagnostic())
        owner.draw{}
        tree.recorded()
        val focused=tree.revision()
        assertNotNull(focused)
        assertNotEquals(initial,focused)
        owner.geometry=geometry(0f)
        tree.recorded()
        assertNull(tree.revision())
        owner.draw{}
        tree.recorded()
        assertNotNull(tree.revision())
        assertNotEquals(focused,tree.revision())
        owner.configure(listOf("new content"),emptyMap()){emptyList()}
        assertNull(tree.revision())
        owner.draw{}
        tree.recorded()
        assertNotNull(tree.revision())
    }
}
