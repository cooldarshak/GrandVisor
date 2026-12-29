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
pub(crate) struct NetworkProgressive {
    stream:ProgressiveAtlas<'static>,
    output_limit:usize,
    initialization:Vec<u8>,
    verified_initialization:bool,
    delivery_proof:Option<(i64,i64,i64)>,
}
#[cfg_attr(not(target_os="android"),allow(dead_code))]
impl NetworkProgressive {
    #[cfg(target_os="android")]
    pub(crate) fn incumbent_rows(&self)->usize { self.stream.incumbent_rows() }

    pub(crate) fn open(packet:&[u8],input_limit:usize,output_limit:usize)->Result<Self,Error>{
        if packet.len()>MAX_ATLAS_BYTES||input_limit==0||input_limit>MAX_ATLAS_BYTES||
            output_limit==0||output_limit>MAX_ATLAS_BYTES{return Err(Error::Limit);}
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
        let atlas=Atlas::new_with_picture_options(&inits[..feeds],Grid{
            width,height,columns:&columns[..cols],rows:&row_sizes[..rows],
            cells:&cells[..cols*rows],frame_rate:rate,
        },track,loop_filter,full_canvas)?;
        if !expected.is_empty()&&atlas.initialization()!=expected{return Err(Error::Metadata);}
        let initialization=atlas.initialization().to_vec();
        let stream=atlas.into_progressive(&lengths[..feeds],sequence,output_limit)?;
        Ok(Self{stream,output_limit,initialization,verified_initialization:!expected.is_empty(),delivery_proof:None})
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
                    assert_eq!(run([0,2,1]), run([2,1,0]));
                }
                let queued = units.len();
                crate::fragment_storage::assert_pinned_prefix(units, result, 4 + init.len(), part + 1);
                println!("cold=1 canvas={flags} part={part} before_eof={early} matched=true pinned_units={queued}");
            }
        }
    }
}
