//! Bounded container-only replacement, preserving opaque source protection
//! and non-video metadata. No cryptographic operation or key access.
const MAX_INIT: usize = 2 * 1024 * 1024;

fn read32(b: &[u8], at: usize) -> Option<u32> {
    Some(u32::from_be_bytes(b.get(at..at.checked_add(4)?)?.try_into().ok()?))
}
fn write(b: &mut [u8], at: usize, value: &[u8]) -> Option<()> {
    b.get_mut(at..at.checked_add(value.len())?)?.copy_from_slice(value);
    Some(())
}
fn n(v: i32) -> Option<usize> { usize::try_from(v).ok() }
fn box_size(b: &[u8], start: usize, header: usize) -> Option<usize> {
    let size = read32(b,start)?;
    match header {
        8 if size >= 8 => Some(size as usize),
        16 if size == 1 => usize::try_from(u64::from_be_bytes(
            b.get(start.checked_add(8)?..start.checked_add(16)?)?.try_into().ok()?)).ok(),
        _ => None
    }
}

// Layout is produced by independent Kotlin BMFF parsing. Recheck all
// extents and ancestor types here; output is independently inspected again.
pub(crate) fn pack(source: &[u8], hvcc: &[u8], layout: &[i32]) -> Option<Vec<u8>> {
    if source.len() > MAX_INIT || hvcc.len() > MAX_INIT || layout.len() != 27 { return None; }
    let start = n(layout[0])?;
    let end = n(layout[1])?;
    let entry_dims = n(layout[2])?;
    let tkhd_dims = n(layout[3])?;
    let width = u16::try_from(layout[4]).ok()?;
    let height = u16::try_from(layout[5]).ok()?;
    if width == 0 || height == 0 || start >= end || end > source.len()
        || source.get(start.checked_add(4)?..start.checked_add(8)?)? != b"hvcC"
        || hvcc.get(4..8)? != b"hvcC" || read32(hvcc,0)? as usize != hvcc.len()
        || entry_dims.checked_add(4)? > start || tkhd_dims.checked_add(8)? > source.len()
        || (tkhd_dims < end && tkhd_dims.checked_add(8)? > start) { return None; }
    let old = end.checked_sub(start)?;
    let old_header = if read32(source,start)? == 1 { 16 } else { 8 };
    if box_size(source,start,old_header)? != old { return None; }
    let length = source.len().checked_sub(old)?.checked_add(hvcc.len())?;
    if length == 0 || length > MAX_INIT { return None; }
    let expected = [b"encv",b"stsd",b"stbl",b"minf",b"mdia",b"trak",b"moov"];
    let mut last = start;
    let mut last_end = end;
    for (i, triple) in layout[6..].chunks_exact(3).enumerate() {
        let at = n(triple[0])?; let header = n(triple[1])?; let proposed = n(triple[2])?;
        let size = box_size(source,at,header)?;
        let bound = at.checked_add(size)?;
        if at.checked_add(header)? > last || bound < last_end || bound > source.len()
            || source.get(at.checked_add(4)?..at.checked_add(8)?)? != expected[i]
            || proposed != size.checked_sub(old)?.checked_add(hvcc.len())? || proposed < header { return None; }
        if i == 5 {
            // The dimensions must be the final two fixed-point fields of
            // the unique direct tkhd child belonging to this video's trak.
            let mut cursor=at.checked_add(header)?;
            let mut found=false;
            let mut children=0;
            while cursor < bound {
                children+=1;
                if children>20_000 || bound-cursor<8 { return None; }
                let h=if read32(source,cursor)?==1 {16} else {8};
                let extent=box_size(source,cursor,h)?;
                if extent<h || extent>bound-cursor {return None;}
                if source.get(cursor+4..cursor+8)?==b"tkhd" {
                    let payload=match source.get(cursor+h)? {0=>84,1=>96,_=>return None};
                    if found || extent!=h+payload || cursor+extent-8!=tkhd_dims{return None;}
                    found=true;
                }
                cursor+=extent;
            }
            if !found {return None;}
        }
        last = at; last_end = bound;
    }
    let entry = n(layout[6])?;
    if entry_dims != entry.checked_add(n(layout[7])?)?.checked_add(24)? { return None; }
    let mut out = Vec::new();
    out.try_reserve_exact(length).ok()?;
    out.extend_from_slice(&source[..start]); out.extend_from_slice(hvcc); out.extend_from_slice(&source[end..]);
    for triple in layout[6..].chunks_exact(3) {
        let at = n(triple[0])?; let header = n(triple[1])?; let size = n(triple[2])?;
        if header == 8 { write(&mut out,at,&u32::try_from(size).ok()?.to_be_bytes())?; }
        else { write(&mut out,at.checked_add(8)?,&(size as u64).to_be_bytes())?; }
    }
    let tkhd = if tkhd_dims >= end { tkhd_dims.checked_sub(old)?.checked_add(hvcc.len())? } else { tkhd_dims };
    write(&mut out,entry_dims,&width.to_be_bytes())?;
    write(&mut out,entry_dims.checked_add(2)?,&height.to_be_bytes())?;
    write(&mut out,tkhd,&(u32::from(width)<<16).to_be_bytes())?;
    write(&mut out,tkhd.checked_add(4)?,&(u32::from(height)<<16).to_be_bytes())?;
    Some(out)
}

#[cfg(test)]
mod tests {
    use super::*;
    fn bx(kind:&[u8;4], payload:&[u8])->Vec<u8>{
        let mut b=Vec::new();b.extend_from_slice(&((8+payload.len()) as u32).to_be_bytes());
        b.extend_from_slice(kind);b.extend_from_slice(payload);b
    }
    #[test]
    fn bounded_replacement_preserves_unmodified_boxes_and_shifts_later_tkhd(){
        let hvcc=bx(b"hvcC",&[1,2,3]);
        let sinf=bx(b"sinf",&[9,8,7]);
        let mut ep=vec![0;78];ep.extend_from_slice(&hvcc);ep.extend_from_slice(&sinf);
        let encv=bx(b"encv",&ep);
        let mut sp=vec![0;8];sp.extend_from_slice(&encv);
        let stsd=bx(b"stsd",&sp);
        let stbl=bx(b"stbl",&stsd); let minf=bx(b"minf",&stbl); let mdia=bx(b"mdia",&minf);
        let tkhd=bx(b"tkhd",&[0;84]);
        let mut tp=mdia.clone();tp.extend_from_slice(&tkhd);
        let trak=bx(b"trak",&tp); let source=bx(b"moov",&trak);
        let entry=56;
        let start=entry+8+78; let end=start+hvcc.len();
        let tkhd_dims=source.len()-8;
        let replacement=bx(b"hvcC",&[4,5,6,7,8]);
        let delta=replacement.len()-hvcc.len();
        let mut layout=vec![start as i32,end as i32,(entry+32) as i32,tkhd_dims as i32,1280,720];
        for at in [entry,entry-16,entry-24,entry-32,entry-40,entry-48,0] {
            layout.extend([at as i32,8,(read32(&source,at).unwrap() as usize+delta) as i32]);
        }
        let out=pack(&source,&replacement,&layout).unwrap();
        assert_eq!(&out[start..start+replacement.len()],replacement.as_slice());
        assert_eq!(&out[start+replacement.len()..start+replacement.len()+sinf.len()],sinf.as_slice());
        assert_eq!(read32(&out,tkhd_dims+delta),Some(1280<<16));
        for wrong in [tkhd_dims-4,0,entry+8] {
            let mut bad=layout.clone(); bad[3]=wrong as i32;
            assert!(pack(&source,&replacement,&bad).is_none());
        }
        let mut bad=source.clone();
        bad[tkhd_dims+8-84]=1;
        assert!(pack(&bad,&replacement,&layout).is_none());
        layout[6]+=1; assert!(pack(&source,&replacement,&layout).is_none());
    }
}
