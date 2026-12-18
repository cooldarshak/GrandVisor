//! Stabilize only the creation and modification dates of a newly muxed,
//! single-track local clear player fixture. Never rewrite stream timing.
use crate::bmff::{BoxView, Boxes};
use std::io::{Read, Seek, SeekFrom, Write};

fn dates(view: BoxView<'_>) -> Option<(u64, usize)> {
    let width = match view.payload.first()? {
        0 => 8,
        1 => 16,
        _ => return None,
    };
    // Require the two subsequent fields (track ID or time scale and
    // reserved field or duration) beyond the FullBox and both dates.
    view.payload.get(..4 + width + 8)?;
    Some(((view.payload_offset + 4) as u64, width))
}

fn plan(input: &mut (impl Read + Seek)) -> Option<[(u64, usize); 3]> {
    let size = input.seek(SeekFrom::End(0)).ok()?;
    if !(8..=32_000_000).contains(&size) {
        return None;
    }
    let mut at = 0;
    let mut movie = None;
    let mut media = false;
    for _ in 0..64 {
        if at == size {
            break;
        }
        input.seek(SeekFrom::Start(at)).ok()?;
        let mut header = [0; 8];
        input.read_exact(&mut header).ok()?;
        let short = u32::from_be_bytes(header[..4].try_into().ok()?);
        let mut payload = at + 8;
        let length = if short == 1 {
            let mut wide = [0; 8];
            input.read_exact(&mut wide).ok()?;
            payload += 8;
            u64::from_be_bytes(wide)
        } else {
            u64::from(short)
        };
        at = at.checked_add(length)?;
        if at < payload || at > size {
            return None;
        }
        match &header[4..] {
            b"moov" if movie.is_none() && at - payload <= 1024 * 1024 => {
                let mut bytes = vec![0; (at - payload) as usize];
                input.read_exact(&mut bytes).ok()?;
                let boxes = Boxes::new(&bytes, payload as usize);
                let track = boxes.clone().require(b"trak").ok()?.children();
                let mdia = track.clone().require(b"mdia").ok()?.children();
                movie = Some([
                    dates(boxes.require(b"mvhd").ok()?)?,
                    dates(track.require(b"tkhd").ok()?)?,
                    dates(mdia.require(b"mdhd").ok()?)?,
                ]);
            }
            b"mdat" if at > payload => media = true,
            b"ftyp" | b"wide" | b"free" | b"skip" => {}
            _ => return None,
        }
    }
    if at != size || !media {
        return None;
    }
    movie
}

pub(crate) fn stabilize(file: &mut (impl Read + Write + Seek)) -> std::io::Result<bool> {
    // Unknown layouts remain byte-exact and may simply miss reuse. Any
    // error after starting a write invalidates the entire temporary file.
    let Some(fields) = plan(file) else {
        return Ok(false);
    };
    for (offset, length) in fields {
        file.seek(SeekFrom::Start(offset))?;
        file.write_all(&[0; 16][..length])?;
    }
    file.flush()?;
    Ok(true)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Cursor;
    fn atom(kind: &[u8; 4], payload: &[u8]) -> Vec<u8> {
        [
            &((8 + payload.len()) as u32).to_be_bytes()[..],
            kind,
            payload,
        ]
        .concat()
    }
    fn sample(v: u8, stamp: u8) -> Vec<u8> {
        let mut bytes = vec![v, 0, 0, 1];
        bytes.extend(vec![stamp; if v == 0 { 8 } else { 16 }]);
        bytes.extend([42; 32]);
        let media = atom(b"mdia", &atom(b"mdhd", &bytes));
        let track = atom(b"trak", &[atom(b"tkhd", &bytes), media].concat());
        let moov = atom(b"moov", &[atom(b"mvhd", &bytes), track].concat());
        [atom(b"ftyp", b"isom"), atom(b"mdat", b"mvhd12345678"), moov].concat()
    }
    #[test]
    fn dates_only_and_idempotent() {
        for version in 0..=1 {
            let mut video = Cursor::new(sample(version, 93));
            for _ in 0..2 {
                assert!(stabilize(&mut video).unwrap());
                assert_eq!(*video.get_ref(), sample(version, 0));
            }
        }
    }
    #[test]
    fn ambiguous_truncated_or_unsupported_never_partly_written() {
        let valid = sample(0, 44);
        for data in [
            valid[..valid.len() - 1].to_vec(),
            sample(2, 44),
            [valid.clone(), valid.clone()].concat(),
            [valid, atom(b"pssh", b"")].concat(),
        ] {
            let mut video = Cursor::new(data.clone());
            assert!(!stabilize(&mut video).unwrap());
            assert_eq!(video.into_inner(), data);
        }
    }
}
