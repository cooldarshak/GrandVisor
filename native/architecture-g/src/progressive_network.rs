//! Bounded owned progressive state for real clear media response prefixes.
//! No output is published before complete validation and the caller's parity gate.
use crate::bmff::{Error,Reader,MAX_ATLAS_BYTES};
use crate::clear_atlas::{Atlas,Cell,DeliveryError,Grid,MAX_FEEDS,ProgressiveAtlas,FragmentOutput};

/// Only the exact active owner may be removed. A different active id means
/// this stale handle was already retired and must not disturb its successor.
pub(crate) fn progressive_handle_is_active(active_id:Option<i64>,handle:i64)->bool{
    active_id==Some(handle)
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
        let flag=reader.u16()?;
        if track==0||sequence==0||!(2..=MAX_FEEDS).contains(&feeds)||
            !(1..=20).contains(&cols)||!(1..=22).contains(&rows)||flag>1{return Err(Error::Limit);}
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
        let atlas=Atlas::new_with_filter(&inits[..feeds],Grid{
            width,height,columns:&columns[..cols],rows:&row_sizes[..rows],
            cells:&cells[..cols*rows],frame_rate:rate,
        },track,flag!=0)?;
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
    fn rejects_invalid_configuration_and_capacity(){
        assert!(NetworkProgressive::open(b"GBS1",1024,1024).is_err());
        assert!(NetworkProgressive::open(b"GBS1",0,1024).is_err());
        assert!(NetworkProgressive::open(b"GBS1",1024,MAX_ATLAS_BYTES+1).is_err());
    }
}
