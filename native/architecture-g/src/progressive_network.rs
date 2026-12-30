//! Bounded owned progressive state for real clear media response prefixes.
//! No output is published before complete validation and the caller's parity gate.
use crate::bmff::{Error,Reader,MAX_ATLAS_BYTES};
use crate::clear_atlas::{Atlas,Cell,DeliveryError,Grid,MAX_FEEDS,ProgressiveAtlas,FragmentOutput};

/// Only the exact active owner may be removed. A different active id means
/// this stale handle was already retired and must not disturb its successor.
pub(crate) fn progressive_handle_is_active(active_id:Option<i64>,handle:i64)->bool{
    active_id==Some(handle)
}

// Keep the existing loop-filter bit independent of the ordinary atlas
// packet's full-canvas flag. All remaining bits are reserved.
fn progressive_picture_options(flags: u16) -> Result<(bool, bool), Error> {
    if flags & !0x8001 != 0 {
        return Err(Error::Limit);
    }
    Ok((flags & 1 != 0, flags & 0x8000 != 0))
}

#[cfg_attr(not(target_os="android"),allow(dead_code))]
struct ProgressiveConfiguration<'a> {
    track: u32,
    sequence: u32,
    width: u32,
    height: u32,
    rate: (u32,u32),
    loop_filter: bool,
    full_canvas: bool,
    cols: usize,
    rows: usize,
    feeds: usize,
    columns: [u32;20],
    row_sizes: [u32;22],
    cells: [Cell;440],
    #[cfg(any(target_os="android",test))]
    geometry: &'a [u8],
    expected: &'a [u8],
    inits: [&'a [u8];MAX_FEEDS],
    lengths: [usize;MAX_FEEDS],
}

#[cfg_attr(not(target_os="android"),allow(dead_code))]
impl<'a> ProgressiveConfiguration<'a> {
    fn parse(packet: &'a [u8], input_limit: usize) -> Result<Self,Error> {
        if packet.len()>MAX_ATLAS_BYTES||input_limit==0||input_limit>MAX_ATLAS_BYTES{return Err(Error::Limit);}
        let mut reader=Reader::new(packet);
        if reader.take(4)?!=b"GBS1"{return Err(Error::Metadata);}
        let track=reader.u32()?;
        let sequence=reader.u32()?;
        let width=reader.u32()?;
        let height=reader.u32()?;
        let rate=(reader.u32()?,reader.u32()?);
        let feeds=usize::from(reader.u16()?);
        let cols=usize::from(reader.u16()?);
        let rows=usize::from(reader.u16()?);
        let (loop_filter, full_canvas) = progressive_picture_options(reader.u16()?)?;
        if track==0||sequence==0||!(2..=MAX_FEEDS).contains(&feeds)||
            !(1..=20).contains(&cols)||!(1..=22).contains(&rows){return Err(Error::Limit);}
        let mut columns=[0u32;20];
        let mut row_sizes=[0u32;22];
        for item in &mut columns[..cols]{*item=reader.u32()?;}
        for item in &mut row_sizes[..rows]{*item=reader.u32()?;}
        let mut cells=[Cell{feed:0,tile:0};440];
        for item in &mut cells[..cols*rows]{item.feed=usize::from(reader.u16()?);item.tile=usize::from(reader.u16()?);}
        #[cfg(any(target_os="android",test))]
        let geometry=&packet[..packet.len()-reader.rest().len()];
        let init_len=reader.u32()? as usize;
        let expected=reader.take(init_len)?;
        // Empty expected init is only a speculative cold candidate. The JNI
        // caller must match both init and media to the independent reference.
        let mut inits=[&[][..];MAX_FEEDS];
        let mut lengths=[0usize;MAX_FEEDS];
        let mut total=0usize;
        for i in 0..feeds{
            let n=reader.u32()? as usize;
            let size=reader.u32()? as usize;
            inits[i]=reader.take(n)?;
            if inits[i].is_empty()||size==0{return Err(Error::Metadata);}
            lengths[i]=size;
            total=total.checked_add(size).ok_or(Error::Limit)?;
        }
        reader.finish()?;
        if total>input_limit{return Err(Error::Limit);}
        Ok(Self { track,sequence,width,height,rate,loop_filter,full_canvas,cols,rows,feeds,
            columns,row_sizes,cells,expected,inits,lengths,
            #[cfg(any(target_os="android",test))]
            geometry,
        })
    }

    fn atlas(&self) -> Result<Atlas,Error> {
        let atlas=Atlas::new_with_picture_options(&self.inits[..self.feeds],Grid {
            width:self.width, height:self.height, columns:&self.columns[..self.cols],
            rows:&self.row_sizes[..self.rows], cells:&self.cells[..self.cols*self.rows],
            frame_rate:self.rate,
        },self.track,self.loop_filter,self.full_canvas)?;
        if !self.expected.is_empty() && atlas.initialization()!=self.expected {
            return Err(Error::Metadata);
        }
        Ok(atlas)
    }

    fn open(&self, output_limit: usize) -> Result<NetworkProgressive,Error> {
        if output_limit==0 || output_limit>MAX_ATLAS_BYTES { return Err(Error::Limit); }
        let atlas=self.atlas()?;
        let initialization=atlas.initialization().to_vec();
        let stream=atlas.into_progressive(&self.lengths[..self.feeds],self.sequence,output_limit)?;
        Ok(NetworkProgressive { stream,output_limit,initialization,
            verified_initialization:!self.expected.is_empty(),delivery_proof:None,next_delivery:0 })
    }
}

#[cfg(any(target_os="android",test))]
#[derive(Clone, Copy, PartialEq, Eq)]
pub(crate) struct StagedWindow {
    pub owner: i64,
    pub start_us: i64,
    pub duration_us: i64,
}

#[cfg(any(target_os="android",test))]
pub(crate) const MAX_STAGED_CONFIG: usize=2*1024*1024;

#[cfg(any(target_os="android",test))]
pub(crate) struct StagedNetworkProgressive {
    stream: NetworkProgressive,
    config: Vec<u8>,
    window: StagedWindow,
    created: std::time::Instant,
    input_limit: usize,
    lengths: [usize; MAX_FEEDS],
    written: [usize; MAX_FEEDS],
    incumbents: usize,
}

#[cfg_attr(not(target_os="android"),allow(dead_code))]
#[cfg(any(target_os="android",test))]
impl StagedNetworkProgressive {
    pub(crate) fn open(config: Vec<u8>, input_limit: usize, output_limit: usize,
                       window: StagedWindow) -> Result<Self,Error> {
        const MAX_RESIDENT_INPUT:usize=24*1024*1024;
        if config.len()>MAX_STAGED_CONFIG || input_limit>MAX_ATLAS_BYTES ||
            window.owner<=0 || window.start_us<0 ||
            window.duration_us<=0 || window.start_us.checked_add(window.duration_us).is_none() {
            return Err(Error::Metadata);
        }
        let parsed=ProgressiveConfiguration::parse(&config,input_limit.min(MAX_RESIDENT_INPUT))?;
        // Reserve only a sentinel extent for the unknown camera. The body
        // and its real track metadata can enter only through a fresh bind.
        if parsed.lengths[parsed.feeds-1]!=1 { return Err(Error::Metadata); }
        let stream=parsed.open(output_limit)?;
        let lengths = parsed.lengths;
        let incumbents = parsed.feeds - 1;
        Ok(Self { stream,config,window,created:std::time::Instant::now(),input_limit,
            lengths, incumbents, written: [0; MAX_FEEDS] })
    }

    pub(crate) fn expired(&self) -> bool {
        self.created.elapsed()>=std::time::Duration::from_secs(4)
    }

    pub(crate) fn incumbent_rows(&self) -> usize { self.stream.stream.incumbent_rows() }

    /// Only the staging registry supplies whole, privately copied cache
    /// bodies. An ordinary network push cannot declare an extent. Check every
    /// offset against the full array length, including after the first chunk.
    pub(crate) fn push_body(&mut self, feed: usize, offset: usize, count: usize, size: usize,
                            fill: impl FnOnce(&mut [u8])->bool) -> Result<usize,Error> {
        if self.expired() || count==0 || count>64*1024 { return Err(Error::Limit); }
        if feed >= self.incumbents || self.written[feed] != offset ||
            size <= 1 || offset.checked_add(count).ok_or(Error::Extent)? > size {
            return Err(Error::Extent);
        }
        if self.lengths[feed] == 1 {
            let total = self.lengths.iter().sum::<usize>().checked_add(size - 1).ok_or(Error::Limit)?;
            if offset != 0 || total > self.input_limit.min(24*1024*1024) { return Err(Error::Limit); }
            self.stream.stream.declare_staged_incumbent(feed, size)?;
            self.lengths[feed] = size;
        }
        if size != self.lengths[feed] { return Err(Error::Extent); }
        self.stream.stream.push_staged_incumbent(feed,count,fill)?;
        self.written[feed] += count;
        Ok(0)
    }

    /// Caller owns and validates the incumbent fragments' exact resource
    /// identities. Native also fences the layout, lease and programme
    /// window, and validates the actual camera's init before any delivery.
    pub(crate) fn bind(mut self, config: &[u8], input_limit: usize, output_limit: usize,
                       window: StagedWindow) -> Result<NetworkProgressive,Error> {
        if self.expired() || window!=self.window || config.len()>MAX_STAGED_CONFIG {
            return Err(Error::Metadata);
        }
        let prepared=ProgressiveConfiguration::parse(&self.config,self.input_limit)?;
        let actual=ProgressiveConfiguration::parse(config,input_limit.min(self.input_limit))?;
        let incumbents=prepared.feeds-1;
        // The sequence only labels a packaged parent. The layout, owner
        // and the exact playback window still have to match.
        if prepared.feeds != actual.feeds || !(1..=96).contains(&self.incumbent_rows()) ||
            prepared.geometry[..8]!=actual.geometry[..8] ||
            prepared.geometry[12..]!=actual.geometry[12..] ||
            prepared.inits[..incumbents]!=actual.inits[..incumbents] ||
            self.lengths[..incumbents]!=actual.lengths[..incumbents] ||
            self.written[..incumbents]!=actual.lengths[..incumbents] ||
            actual.lengths[incumbents]<=1 {
            return Err(Error::Metadata);
        }
        let atlas=actual.atlas()?;
        let limit=output_limit.min(self.stream.output_limit);
        self.stream.stream.bind_incoming(atlas,actual.lengths[incumbents],actual.sequence,limit)?;
        self.stream.output_limit=limit;
        self.stream.verified_initialization = !actual.expected.is_empty();
        Ok(self.stream)
    }
}

#[cfg_attr(not(target_os="android"),allow(dead_code))]
pub(crate) struct NetworkProgressive {
    stream:ProgressiveAtlas<'static>,
    output_limit:usize,
    initialization:Vec<u8>,
    verified_initialization:bool,
    delivery_proof:Option<(i64,i64,i64)>,
    next_delivery:usize,
}
#[cfg_attr(not(target_os="android"),allow(dead_code))]
impl NetworkProgressive {
    #[cfg(target_os="android")]
    pub(crate) fn incumbent_rows(&self)->usize { self.stream.incumbent_rows() }

    pub(crate) fn open(packet:&[u8],input_limit:usize,output_limit:usize)->Result<Self,Error>{
        ProgressiveConfiguration::parse(packet,input_limit)?.open(output_limit)
    }
    pub(crate) fn push_with(&mut self,feed:usize,count:usize,
                            fill:impl FnOnce(&mut [u8])->bool)->Result<usize,Error>{
        if count==0||count>64*1024{return Err(Error::Limit);}
        self.stream.push_with(feed,count,fill)?;
        Ok(self.stream.pictures_prepared())
    }
    pub(crate) fn single_body(&mut self, feed:usize, end:usize)->Result<(),Error>{
        self.stream.single_body(feed,end)
    }
    pub(crate) fn attest_tail(&mut self, feed:usize, tail:Vec<u8>)->Result<(),Error>{
        self.stream.attest_tail(feed,tail)
    }
    pub(crate) fn prove_first_independent_unit(&self,max_bytes:usize)->Result<usize,Error>{
        let mut unit=self.stream.first_independent_unit(max_bytes)?;
        let len=unit.len();
        unit.fill(0);
        Ok(len)
    }
    /// Cold is explicit (start=-1); the caller must independently validate
    /// the returned Rust initialization before making the first lease visible.
    /// Subsequent units require the exact same qualified timeline request.
    pub(crate) fn delivery_unit(&mut self,ordinal:usize,max_bytes:usize,start:i64,duration:i64,step:i64)
        ->Result<(Vec<u8>,i64,&[u8]),DeliveryError>{
        if ordinal != self.next_delivery { return Err(DeliveryError::General(Error::Metadata)); }
        if (start>=0)!=self.verified_initialization {return Err(DeliveryError::General(Error::Metadata));}
        if start < -1{return Err(DeliveryError::InvalidRequestTiming);}
        let proof=(start,duration,step);
        let (unit,clock)=if ordinal==0{
            let unit=self.stream.first_delivery_unit_diagnostic(max_bytes,start,duration,step)?;
            self.delivery_proof=Some(proof);
            unit
        }else{
            if self.delivery_proof!=Some(proof){return Err(DeliveryError::General(Error::Metadata));}
            self.stream.continuation_unit(ordinal,max_bytes)?
        };
        let init=if ordinal==0 && !self.verified_initialization{self.initialization.as_slice()}else{&[]};
        Ok((unit,clock,init))
    }
    // Only a lease descriptor successfully transferred through JNI counts.
    // On temporary arena pressure the same ordinal may be prepared again.
    pub(crate) fn confirm_delivery(&mut self, ordinal: usize) -> bool {
        if ordinal != self.next_delivery || self.delivery_proof.is_none() { return false; }
        let Some(next) = ordinal.checked_add(1) else { return false; };
        self.next_delivery = next;
        true
    }
    pub(crate) fn finish(self)->Result<Vec<u8>,Error>{
        // Build the final JNI packet directly. Reserve its initialization
        // prefix, then write the verified complete media into the same Vec.
        // finish_to still performs full-input parsing and extent parity.
        let start=4usize.checked_add(self.initialization.len()).ok_or(Error::Limit)?;
        let ceiling=start.checked_add(self.output_limit).ok_or(Error::Limit)?.min(MAX_ATLAS_BYTES);
        if start>=ceiling{return Err(Error::Limit);}
        let mut packet=Vec::new();
        let n=self.stream.finish_to(FragmentOutput::Owned{packet:&mut packet,start,ceiling})?;
        if start.checked_add(n)!=Some(packet.len()){return Err(Error::Extent);}
        packet[..4].copy_from_slice(&u32::try_from(self.initialization.len()).map_err(|_|Error::Limit)?.to_be_bytes());
        packet[4..start].copy_from_slice(&self.initialization);
        Ok(packet)
    }
}

#[cfg(test)]
mod tests{
    use super::*;
    #[test]
    fn stale_close_never_matches_or_retires_successor(){
        assert!(progressive_handle_is_active(Some(41),41));
        assert!(!progressive_handle_is_active(None,41));
        assert!(!progressive_handle_is_active(Some(42),41));
    }

    #[test]
    fn canvas_and_seam_are_independent_and_reserved_bits_are_rejected() {
        for flags in 0..=u16::MAX {
            let expected = match flags {
                0 => Some((false, false)),
                1 => Some((true, false)),
                0x8000 => Some((false, true)),
                0x8001 => Some((true, true)),
                _ => None,
            };
            assert_eq!(progressive_picture_options(flags).ok(), expected);
        }
    }

    #[test]
    fn rejects_invalid_configuration_and_capacity(){
        assert!(NetworkProgressive::open(b"GBS1",1024,1024).is_err());
        assert!(NetworkProgressive::open(b"GBS1",0,1024).is_err());
        assert!(NetworkProgressive::open(b"GBS1",1024,MAX_ATLAS_BYTES+1).is_err());
    }

    fn compare_staged(packet: &[u8], bodies: &[&[u8]], expected: &[u8]) {
        let parsed=ProgressiveConfiguration::parse(packet,MAX_ATLAS_BYTES).unwrap();
        let incoming=bodies.len()-1;
        // The placeholder is equivalent but its raw initialization is
        // distinct, as two sources can have different container metadata.
        let mut placeholder=parsed.inits[incoming].to_vec();
        placeholder.extend_from_slice(b"\0\0\0\x08free");
        let make=|init:&[u8],length:usize|{
            let mut config=parsed.geometry.to_vec();
            config.extend_from_slice(&0u32.to_be_bytes());
            for (&source,&body) in parsed.inits[..incoming].iter().zip(&bodies[..incoming]) {
                config.extend_from_slice(&(source.len() as u32).to_be_bytes());
                config.extend_from_slice(&(body.len() as u32).to_be_bytes());
                config.extend_from_slice(source);
            }
            config.extend_from_slice(&(init.len() as u32).to_be_bytes());
            config.extend_from_slice(&(length as u32).to_be_bytes());
            config.extend_from_slice(init);
            config
        };
        let window=StagedWindow{owner:19,start_us:5_000_000,duration_us:720_000};
        let stage=|truncate:bool|{
            let mut stage=StagedNetworkProgressive::open(make(&placeholder,1),
                MAX_ATLAS_BYTES,MAX_ATLAS_BYTES,window).unwrap();
            for (lane,body) in bodies[..incoming].iter().enumerate() {
                let length=if truncate && lane==0 {body.len()-1}else{body.len()};
                // Several retained feeds can arrive separately. The ready
                // rows must contain all incumbents and no incoming picture.
                for (n,chunk) in body[..length].chunks(4096).enumerate() {
                    assert_eq!(stage.push_body(lane,n*4096,chunk.len(),body.len(),|dst|{dst.copy_from_slice(chunk);true}),Ok(0));
                }
            }
            assert_eq!(stage.incumbent_rows()>0,!truncate);
            stage
        };
        let bind=|stage:StagedNetworkProgressive,config:&[u8],window|
            stage.bind(config,MAX_ATLAS_BYTES,MAX_ATLAS_BYTES,window);
        let push=|stream:&mut NetworkProgressive,lane,body:&[u8]|{
            for chunk in body.chunks(4096) {
                stream.push_with(lane,chunk.len(),|dst|{dst.copy_from_slice(chunk);true}).unwrap();
            }
        };
        // Missing incumbents arrive in reverse order. No extent can be
        // inferred from a partial append, replaced or shifted mid-transfer.
        let mut later = make(&placeholder, 1);
        let mut cursor = parsed.geometry.len() + 4;
        for init in &parsed.inits[..incoming] {
            later[cursor+4..cursor+8].copy_from_slice(&1u32.to_be_bytes());
            cursor += 8 + init.len();
        }
        let mut partial = StagedNetworkProgressive::open(later, MAX_ATLAS_BYTES,MAX_ATLAS_BYTES,window).unwrap();
        for size in [0,1,24*1024*1024+1,usize::MAX] {
            assert!(partial.push_body(0,0,1,size,|_|panic!("invalid extent copied")).is_err());
        }
        assert!(partial.push_body(incoming,0,1,32,|_|false).is_err());
        for lane in (0..incoming).rev() {
            let body = bodies[lane];
            assert!(partial.push_body(lane,1,1,body.len(),|_|false).is_err());
            for (n,chunk) in body.chunks(4096).enumerate() {
                let offset = n*4096;
                partial.push_body(lane,offset,chunk.len(),body.len(),|dst|{dst.copy_from_slice(chunk);true}).unwrap();
                assert!(partial.push_body(lane,0,1,body.len(),|_|false).is_err());
                assert!(partial.push_body(lane,offset+chunk.len(),1,body.len()+1,|_|false).is_err());
                assert!(partial.stream.stream.declare_staged_incumbent(lane,body.len()).is_err());
            }
            if lane > 0 { assert_eq!(partial.incumbent_rows(),0); }
        }
        let mut incremental = bind(partial,packet,window).unwrap();
        push(&mut incremental,incoming,bodies[incoming]);
        assert_eq!(incremental.finish().unwrap(),expected);

        let mut bound=bind(stage(false),packet,window).unwrap();
        push(&mut bound,incoming,bodies[incoming]);
        assert_eq!(bound.finish().unwrap(),expected);

        assert!(bind(stage(true),packet,window).is_err());
        assert!(bind(stage(false),packet,StagedWindow{owner:20,..window}).is_err());
        assert!(bind(stage(false),packet,StagedWindow{start_us:window.start_us+1,..window}).is_err());
        let mut expired=stage(false);
        expired.created-=std::time::Duration::from_secs(4);
        assert!(bind(expired,packet,window).is_err());
        let mut layout=packet.to_vec();
        layout[15]^=1;
        assert!(bind(stage(false),&layout,window).is_err());
        assert!(bind(stage(false),&make(b"bad init",bodies[incoming].len()),window).is_err());
        let mut incumbent=packet.to_vec();
        let init_start=parsed.geometry.len()+4+parsed.expected.len()+8;
        incumbent[init_start+4]^=1;
        assert!(bind(stage(false),&incumbent,window).is_err());
        assert!(stage(false).bind(packet,1,MAX_ATLAS_BYTES,window).is_err());
        assert!(stage(false).bind(packet,MAX_ATLAS_BYTES,1,window).is_err());

        let mut bound=bind(stage(false),packet,window).unwrap();
        push(&mut bound,incoming,&bodies[incoming][..bodies[incoming].len()-1]);
        assert!(bound.finish().is_err());
        let mut bound=bind(stage(false),packet,window).unwrap();
        let mut wrong_clock=bodies[incoming].to_vec();
        let tfdt=wrong_clock.windows(4).position(|part|part==b"tfdt").unwrap();
        let last_byte=tfdt+if wrong_clock[tfdt+4]==1{15}else{11};
        wrong_clock[last_byte]^=1;
        let error = wrong_clock.chunks(4096).try_for_each(|chunk| {
            bound.push_with(incoming,chunk.len(),|dst|{dst.copy_from_slice(chunk);true}).map(|_| ())
        });
        assert_eq!(error, Err(Error::Timing));
        assert!(bound.finish().is_err());

        let mut new_sequence=packet.to_vec();
        new_sequence[8..12].copy_from_slice(&998u32.to_be_bytes());
        let mut bound=bind(stage(false),&new_sequence,window).unwrap();
        push(&mut bound,incoming,bodies[incoming]);
        let mut ordinary=NetworkProgressive::open(&new_sequence,MAX_ATLAS_BYTES,MAX_ATLAS_BYTES).unwrap();
        for (lane,body) in bodies.iter().enumerate() { push(&mut ordinary,lane,body); }
        assert_eq!(bound.finish().unwrap(),ordinary.finish().unwrap());

        if std::env::var_os("GRANDVISOR_STAGED_CUT_BENCH").is_some() {
            use crate::cmaf_input::{Fragment,Initialization};
            use std::time::Instant;
            let first_init=Initialization::parse(parsed.inits[0]).unwrap();
            let programme=Fragment::parse(bodies[0],&first_init).unwrap();
            let step=i64::from(programme.samples[0].duration);
            let duration=programme.samples.iter().map(|s|i64::from(s.duration)).sum();
            let run=|prebuilt:bool|{
                let prep=Instant::now();
                let staged=prebuilt.then(||stage(false));
                let prep_ns=prep.elapsed().as_nanos();
                let requested=Instant::now();
                let mut active=if let Some(staged)=staged {
                    bind(staged,packet,window).unwrap()
                } else {
                    let mut active=NetworkProgressive::open(packet,MAX_ATLAS_BYTES,MAX_ATLAS_BYTES).unwrap();
                    for (lane,body) in bodies[..incoming].iter().enumerate() {
                        push(&mut active,lane,body);
                    }
                    active
                };
                let ready_for_camera_ns=requested.elapsed().as_nanos();
                let mut first_unit_ns=None;
                for chunk in bodies[incoming].chunks(4096) {
                    let pictures=active.push_with(incoming,chunk.len(),|dst|{dst.copy_from_slice(chunk);true}).unwrap();
                    if pictures>0 && first_unit_ns.is_none() {
                        if let Ok(unit)=active.delivery_unit(0,MAX_ATLAS_BYTES,-1,duration,step) {
                            std::hint::black_box(unit);
                            first_unit_ns=Some(requested.elapsed().as_nanos());
                        }
                    }
                }
                let end_of_input_ns=requested.elapsed().as_nanos();
                let published=active.finish().unwrap();
                let complete_ns=requested.elapsed().as_nanos();
                assert_eq!(published,expected);
                [prep_ns,ready_for_camera_ns,first_unit_ns.unwrap(),end_of_input_ns,complete_ns]
            };
            for _ in 0..10 { run(true); run(false); }
            let mut measured=[Vec::new(),Vec::new()];
            for i in 0..120 {
                for index in [i%2,1-i%2] { measured[index].push(run(index==1)); }
            }
            for (index,rows) in measured.iter().enumerate() {
                let label=if index==0 {"ordinary"}else{"staged"};
                for (col,name) in ["preparation","open_or_bind","first_unit","end_of_input","verified_parent"].iter().enumerate() {
                    if index==0 && col==0 { continue; }
                    let mut ns:Vec<_>=rows.iter().map(|row|row[col]).collect();
                    ns.sort_unstable();
                    let median=(ns[(ns.len()-1)/2]+ns[ns.len()/2])/2;
                    let p95=ns[(ns.len()*95).div_ceil(100)-1];
                    println!("STAGED_CUT fixture_feeds={} sequence={} mode={label} phase={name} samples={} median_ns={median} p95_ns={p95}",
                        bodies.len(),parsed.sequence,ns.len());
                }
            }
        }
    }

    /// Two independently encoded clear sources repeated in distinct tracker
    /// lanes. Compare a non-tail requested insertion against the encoded-tail
    /// binding, preserving the source at every output coordinate.
    #[test]
    #[ignore = "requires GRANDVISOR_PROGRESSIVE_FIXTURE_DIR"]
    fn staged_non_tail_matches_requested_cells_through_ten_feeds() {
        use crate::{cmaf_input::Initialization, hevc_parameters::Parameters};
        use std::{env, fs, path::PathBuf};
        let root = PathBuf::from(env::var_os("GRANDVISOR_PROGRESSIVE_FIXTURE_DIR").unwrap());
        let inputs = [0,1].map(|n| fs::read(root.join(format!("feed-{n}-init.mp4"))).unwrap());
        let media = [0,1].map(|n| fs::read(root.join(format!("feed-{n}-fragment-0.m4s"))).unwrap());
        let init = Initialization::parse(&inputs[0]).unwrap();
        let source = Parameters::parse(init.configuration.parameter_sets()).unwrap();
        let cols = &source.tile_columns;
        let rows = &source.tile_rows;
        for count in [2usize,4,6,8,10] {
            // A partial final CTB may only be on the canvas edge. In that
            // case use a synthetic horizontal strip for composition parity;
            // this does not qualify any particular hardware decoder width.
            let integral_height = source.prefix.coded_height == source.prefix.height_in_ctbs << source.prefix.log2_ctb;
            let across = if integral_height { match count { 2|4 => 2, 6 => 3, _ => 4 } } else { count };
            assert!(cols.len() * across <= 20);
            let down = count.div_ceil(across);
            let packet = |encoded_to_requested: &[usize]| {
                let mut data = b"GBS1".to_vec();
                for n in [9,1,source.prefix.coded_width*across as u32,source.prefix.coded_height*down as u32,25,1] {
                    data.extend_from_slice(&n.to_be_bytes());
                }
                for n in [count as u16,(cols.len()*across) as u16,(rows.len()*down) as u16,0x8000] {
                    data.extend_from_slice(&n.to_be_bytes());
                }
                for n in cols.iter().cycle().take(cols.len()*across).chain(rows.iter().cycle().take(rows.len()*down)) {
                    data.extend_from_slice(&n.to_be_bytes());
                }
                for r in 0..rows.len()*down {
                    for c in 0..cols.len()*across {
                        let cell = (r/rows.len()*across + c/cols.len()) % count;
                        let lane = encoded_to_requested.iter().position(|&i| i == cell).unwrap();
                        let tile = (r%rows.len()) * cols.len() + c%cols.len();
                        data.extend_from_slice(&(lane as u16).to_be_bytes());
                        data.extend_from_slice(&(tile as u16).to_be_bytes());
                    }
                }
                data.extend_from_slice(&0u32.to_be_bytes());
                for &i in encoded_to_requested {
                    data.extend_from_slice(&(inputs[i%2].len() as u32).to_be_bytes());
                    data.extend_from_slice(&(media[i%2].len() as u32).to_be_bytes());
                    data.extend_from_slice(&inputs[i%2]);
                }
                data
            };
            let mut order:Vec<usize> = (0..count).collect();
            let mut ordinary = NetworkProgressive::open(&packet(&order),MAX_ATLAS_BYTES,MAX_ATLAS_BYTES).unwrap();
            for &lane in &order {
                for chunk in media[lane%2].chunks(4096) {
                    ordinary.push_with(lane,chunk.len(),|dst| {dst.copy_from_slice(chunk);true}).unwrap();
                }
            }
            let expected = ordinary.finish().unwrap();
            let selected = order.remove(1);
            order.push(selected);
            let bodies:Vec<_> = order.iter().map(|i| media[i%2].as_slice()).collect();
            compare_staged(&packet(&order), &bodies, &expected);
            println!("STAGED_ORDER feeds={count} requested=1 encoded={} parent_bytes={} parity=true",count-1,expected.len());
        }
    }

    /// Run against the independent JVM output generated for gb_clear_grid.
    /// The camera lane trickles in after the complete programme is resident.
    #[test]
    #[ignore = "requires GRANDVISOR_PROGRESSIVE_FIXTURE_DIR with the generated grid + full-canvas CMAF fixtures"]
    fn cold_indexed_camera_reconstructs_before_eof_and_matches_jvm() {
        use crate::{cmaf_input::Initialization, hevc_parameters::Parameters};
        use std::{env, fs, path::PathBuf};
        let root = PathBuf::from(env::var_os("GRANDVISOR_PROGRESSIVE_FIXTURE_DIR").unwrap());
        let inputs = [0, 1].map(|i| fs::read(root.join(format!("feed-{i}-init.mp4"))).unwrap());
        let parameters = inputs.each_ref().map(|init| {
            let track = Initialization::parse(init).unwrap();
            Parameters::parse(track.configuration.parameter_sets()).unwrap()
        });
        let width: u32 = parameters.iter().map(|p| p.prefix.coded_width).sum();
        let height = parameters[0].prefix.coded_height;
        let columns: Vec<_> = parameters.iter().flat_map(|p| p.tile_columns.iter()).collect();
        let rows = &parameters[0].tile_rows;
        for (flags, expected) in [(0_u16, root.clone()), (0x8000, root.join("full-canvas"))] {
            let init = fs::read(expected.join("grid-init.mp4")).unwrap();
            for part in 0..2_u32 {
                let media = [0, 1].map(|i| fs::read(root.join(format!("feed-{i}-fragment-{part}.m4s"))).unwrap());
                let reference = fs::read(expected.join(format!("grid-fragment-{part}.m4s"))).unwrap();
                let mut packet = b"GBS1".to_vec();
                for value in [9, part + 1, width, height, 25, 1] {
                    packet.extend_from_slice(&value.to_be_bytes());
                }
                for value in [2, columns.len() as u16, rows.len() as u16, flags] {
                    packet.extend_from_slice(&value.to_be_bytes());
                }
                for value in columns.iter().copied().chain(rows.iter()) {
                    packet.extend_from_slice(&value.to_be_bytes());
                }
                for row in 0..rows.len() {
                    for (feed, source) in parameters.iter().enumerate() {
                        let n = source.tile_columns.len();
                        for col in 0..n {
                            packet.extend_from_slice(&(feed as u16).to_be_bytes());
                            packet.extend_from_slice(&((row * n + col) as u16).to_be_bytes());
                        }
                    }
                }
                packet.extend_from_slice(&0u32.to_be_bytes()); // No assumed initialization
                for (source, body) in inputs.iter().zip(&media) {
                    packet.extend_from_slice(&(source.len() as u32).to_be_bytes());
                    packet.extend_from_slice(&(body.len() as u32).to_be_bytes());
                    packet.extend_from_slice(source);
                }
                let mut capture = NetworkProgressive::open(&packet, MAX_ATLAS_BYTES, MAX_ATLAS_BYTES).unwrap();
                let expected = crate::cmaf_input::Fragment::parse(&reference, &Initialization::parse(&init).unwrap()).unwrap();
                let step = i64::from(expected.samples[0].duration);
                let duration = step * expected.samples.len() as i64;
                let mut units = Vec::new();
                let mut early = 0;
                for (lane, body) in media.iter().enumerate() {
                    for (index, chunk) in body.chunks(4096).enumerate() {
                        let pictures = capture.push_with(lane, chunk.len(), |dst| {
                            dst.copy_from_slice(chunk);
                            true
                        }).unwrap();
                        if lane == 0 && (index + 1) * 4096 >= body.len() {
                            assert_eq!(pictures, 0);
                            assert_eq!(capture.stream.incumbent_rows(), expected.samples.len().min(96));
                        }
                        if lane == 1 && (index + 1) * 4096 < body.len() {
                            early = pictures;
                            while pictures > 8 * units.len() {
                                let ordinal = units.len();
                                let (unit, clock, cold_init) = capture.delivery_unit(
                                    ordinal, 2 * 1024 * 1024, -1, duration, step).unwrap();
                                if ordinal == 0 { assert_eq!(cold_init, init); }
                                else { assert!(cold_init.is_empty()); }
                                let first = if ordinal == 0 { 0 } else { 1 + (ordinal - 1) * 8 };
                                assert_eq!(clock, expected.samples[first].decode_time);
                                assert!(capture.confirm_delivery(ordinal));
                                assert!(!capture.confirm_delivery(ordinal));
                                assert!(capture.delivery_unit(ordinal,2*1024*1024,-1,duration,step).is_err());
                                assert!(capture.delivery_unit(ordinal+2,2*1024*1024,-1,duration,step).is_err());
                                units.push(unit);
                            }
                        }
                    }
                }
                assert!(early > 0);
                let result = capture.finish().unwrap();
                assert_eq!(result[..4], (init.len() as u32).to_be_bytes());
                assert_eq!(result[4..4 + init.len()], init);
                assert_eq!(result[4 + init.len()..], reference);
                compare_staged(&packet,&[&media[0],&media[1]],&result);
                // Interleave the two HTTP bodies. Headers for both feeds
                // and some complete output already exist when lane 0 leads.
                let split = [0,1].map(|i| {
                    let fragment = crate::cmaf_input::Fragment::parse(&media[i], &Initialization::parse(&inputs[i]).unwrap()).unwrap();
                    fragment.samples[fragment.samples.len()/2].bytes.as_ptr() as usize - media[i].as_ptr() as usize
                });
                for first in [0,1] {
                    let mut interleaved = NetworkProgressive::open(&packet, MAX_ATLAS_BYTES, MAX_ATLAS_BYTES).unwrap();
                    let push=|c:&mut NetworkProgressive,lane,bytes:&[u8]|bytes.chunks(16384).fold(0,|_,chunk| {
                        c.push_with(lane,chunk.len(),|dst| { dst.copy_from_slice(chunk); true }).unwrap()
                    });
                    for lane in [first,1-first] {
                        push(&mut interleaved,lane,&media[lane][..split[lane]]);
                    }
                    let ready=push(&mut interleaved,0,&media[0][split[0]..]);
                    assert!(ready>0 && ready<expected.samples.len());
                    assert!(interleaved.stream.incumbent_rows()>0);
                    push(&mut interleaved,1,&media[1][split[1]..]);
                    assert_eq!(interleaved.finish().unwrap(),result);
                }
                // Two newcomers. The second feed shares fixture data but
                // has its own lane and independent continuity tracker.
                if flags == 0x8000 {
                    let mut triple = b"GBS1".to_vec();
                    for value in [9, part + 1, width + parameters[1].prefix.coded_width, height, 25, 1] {
                        triple.extend_from_slice(&value.to_be_bytes());
                    }
                    let extra = &parameters[1].tile_columns;
                    for value in [3, (columns.len()+extra.len()) as u16, rows.len() as u16, flags] {
                        triple.extend_from_slice(&value.to_be_bytes());
                    }
                    for n in columns.iter().copied().chain(extra).chain(rows) {
                        triple.extend_from_slice(&n.to_be_bytes());
                    }
                    for row in 0..rows.len() {
                        for (lane, i) in [0,1,1].into_iter().enumerate() {
                            let n = parameters[i].tile_columns.len();
                            for col in 0..n {
                                triple.extend_from_slice(&(lane as u16).to_be_bytes());
                                triple.extend_from_slice(&((row*n+col) as u16).to_be_bytes());
                            }
                        }
                    }
                    triple.extend_from_slice(&0u32.to_be_bytes());
                    for i in [0,1,1] {
                        triple.extend_from_slice(&(inputs[i].len() as u32).to_be_bytes());
                        triple.extend_from_slice(&(media[i].len() as u32).to_be_bytes());
                        triple.extend_from_slice(&inputs[i]);
                    }
                    let run = |order:[usize;3]| {
                        let mut c = NetworkProgressive::open(&triple, MAX_ATLAS_BYTES, MAX_ATLAS_BYTES).unwrap();
                        for (idx,lane) in order.into_iter().enumerate() {
                            for chunk in media[lane.min(1)].chunks(4096) {
                                c.push_with(lane, chunk.len(), |d|{ d.copy_from_slice(chunk);true }).unwrap();
                            }
                            if idx < 2 { assert_eq!(c.stream.pictures_prepared(),0); }
                            if idx == 0 && lane == 0 { assert!(c.stream.incumbent_rows()>0); }
                        }
                        c.finish().unwrap()
                    };
                    // Last-to-first has no leading source until all lanes are ready.
                    let expected=run([0,2,1]);
                    assert_eq!(expected,run([2,1,0]));
                    compare_staged(&triple,&[&media[0],&media[1],&media[1]],&expected);
                }
                let queued = units.len();
                crate::fragment_storage::assert_pinned_prefix(units, result, 4 + init.len(), part + 1);
                println!("cold=1 canvas={flags} part={part} before_eof={early} matched=true pinned_units={queued}");
            }
        }
    }
}
