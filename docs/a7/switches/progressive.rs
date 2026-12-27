// Included in a temporary host copy of the crate root under cfg(test).
// The production prefix parser, timeline checks and writer remain unmodified.
use crate::clear_atlas::{Atlas, Cell, Grid};
use std::{
    env, fs,
    io::{self, Read, Write},
    path::PathBuf,
};

fn main() {
    let path = PathBuf::from(env::args().nth(1).unwrap());
    let inputs: Vec<_> = (0..3)
        .map(|i| fs::read(path.join(format!("{i}.init"))).unwrap())
        .collect();
    let live = env::args().nth(2).as_deref() == Some("play");
    let init: Vec<_> = inputs.iter().map(Vec::as_slice).collect();
    let mut cells = Vec::new();
    for y in 0..4 {
        for x in 0..6 {
            cells.push(if x < 4 {
                Cell {
                    feed: 0,
                    tile: 4 * y + x,
                }
            } else {
                Cell {
                    feed: x - 3,
                    tile: 0,
                }
            });
        }
    }
    let grid = Grid {
        width: 3072,
        height: 1280,
        columns: &[8; 6],
        rows: &[5; 4],
        cells: &cells,
        frame_rate: (50, 1),
    };
    let atlas = Atlas::new(&init, grid, 1).unwrap();
    let mut output = atlas.initialization().to_vec();
    let main = fs::read(path.join("0.frag")).unwrap();
    let onboard = fs::read(path.join("1.frag")).unwrap();
    if env::args().nth(2).as_deref() == Some("suffix") {
        let fresh = fs::read(path.join("2.frag")).unwrap();
        suffix_check(&atlas, &main, &onboard, &fresh);
        return;
    }
    if live {
        // Same canvas before the request. The incumbent fills an unused slot.
        let existing: Vec<_> = cells
            .iter()
            .map(|c| Cell {
                feed: c.feed.min(1),
                tile: c.tile,
            })
            .collect();
        let earlier = Atlas::new(
            &init[..2],
            Grid {
                width: 3072,
                height: 1280,
                columns: &[8; 6],
                rows: &[5; 4],
                cells: &existing,
                frame_rate: (50, 1),
            },
            1,
        )
        .unwrap();
        assert_eq!(earlier.initialization(), atlas.initialization());
        let mut prior = vec![0; 16 << 20];
        let n = earlier
            .write_fragment(&[&main, &onboard], 1, &mut prior)
            .unwrap();
        fs::write(
            path.join("prior.mp4"),
            [earlier.initialization(), &prior[..n]].concat(),
        )
        .unwrap();
        fs::write(path.join("init.mp4"), atlas.initialization()).unwrap();
    }
    let mut reader = io::stdin().lock();
    let mut length = [0u8; 4];
    println!("ready");
    reader.read_exact(&mut length).unwrap();
    let total = u32::from_be_bytes(length) as usize;
    let cap = 16 << 20;
    let mut staged = atlas
        .progressive(&[main.len(), onboard.len(), total], 1)
        .unwrap();
    staged.push(0, &main).unwrap();
    staged.push(1, &onboard).unwrap();
    let mut ordinal = 0;
    let mut count = 0;
    while count < total {
        reader.read_exact(&mut length).unwrap();
        let n = u32::from_be_bytes(length) as usize;
        assert!(n > 0 && n <= total - count);
        let mut data = vec![0; n];
        reader.read_exact(&mut data).unwrap();
        staged.push(2, &data).unwrap();
        count += n;
        let ready = staged.pictures_prepared();
        let previous = output.len();
        while let Some(range) = crate::clear_cmaf::unit_range(96, ordinal) {
            if range.end > ready {
                break;
            }
            let (unit, clock) = if ordinal == 0 {
                staged
                    .first_delivery_unit_diagnostic(cap, 0, 96 * 1800, 1800)
                    .unwrap()
            } else {
                staged.continuation_unit(ordinal, cap).unwrap()
            };
            assert_eq!(clock, range.start as i64 * 1800);
            output.extend_from_slice(&unit);
            ordinal += 1;
        }
        if live {
            println!("{count} {ready} {ordinal} {}", output.len() - previous);
            io::stdout().write_all(&output[previous..]).unwrap();
        } else {
            println!("{count} {ready} {ordinal}");
        }
        io::stdout().flush().unwrap();
    }
    let mut parent = vec![0; cap];
    let bytes = staged.finish(&mut parent).unwrap();
    assert_eq!(ordinal, 13);
    fs::write(path.join("units.mp4"), output).unwrap();
    fs::write(
        path.join("whole.mp4"),
        [atlas.initialization(), &parent[..bytes]].concat(),
    )
    .unwrap();
}

// Same compressed pictures for every condition. Only the final box layout
// varies. Empty index references are sufficient for this structural control.
fn suffix_check(atlas: &Atlas, main: &[u8], onboard: &[u8], fresh: &[u8]) {
    use crate::clear_atlas::DeliveryError;
    let mut styp = 20u32.to_be_bytes().to_vec();
    styp.extend_from_slice(b"stypmsdh");
    styp.extend_from_slice(&0u32.to_be_bytes());
    styp.extend_from_slice(b"msdh");
    let mut sidx = 32u32.to_be_bytes().to_vec();
    sidx.extend_from_slice(b"sidx");
    for n in [0u32, 1, 90000, 0, 0, 0] {
        sidx.extend_from_slice(&n.to_be_bytes());
    }
    let suffix = [styp, sidx].concat();
    let duplicate = [suffix.as_slice(), &8u32.to_be_bytes(), b"moof"].concat();
    let cap = 16 << 20;
    let mut out = vec![0; cap];
    let expected = atlas
        .write_fragment(&[main, onboard, fresh], 1, &mut out)
        .unwrap();
    let full = out[..expected].to_vec();
    // Shape observed on the phone. One 24-byte styp, a version 1
    // sidx with one reference, and no inter-response identity claim.
    let mut index = 24u32.to_be_bytes().to_vec();
    index.extend_from_slice(b"stypmsdh");
    index.extend_from_slice(&0u32.to_be_bytes());
    index.extend_from_slice(b"msdhmsix");
    index.extend_from_slice(&52u32.to_be_bytes());
    index.extend_from_slice(b"sidx");
    for n in [0x0100_0000,1,90_000,0,0,0,0,1,fresh.len() as u32,96*1800,0x9000_0000] {
        index.extend_from_slice(&n.to_be_bytes());
    }
    assert_eq!(index.len(),76);
    for invalid in [false,true] {
        let mut staged=atlas.progressive(&[main.len(),onboard.len(),fresh.len()+index.len()],1).unwrap();
        staged.push(0,main).unwrap();
        staged.push(1,onboard).unwrap();
        let split=fresh.len()*2/11;
        staged.push(2,&fresh[..split]).unwrap();
        assert!(staged.single_body(2,fresh.len()+1).is_err());
        assert!(matches!(staged.first_delivery_unit_diagnostic(cap,0,96*1800,1800),
            Err(DeliveryError::SourceSuffixPending)));
        staged.single_body(2,fresh.len()).unwrap();
        assert!(staged.attest_tail(2,index.clone()).is_err());
        let (first,clock)=staged.first_delivery_unit_diagnostic(cap,0,96*1800,1800).unwrap();
        assert_eq!(clock,0);
        let mut units=[atlas.initialization(),&first].concat();
        let ready=staged.pictures_prepared();
        staged.push(2,&fresh[split..]).unwrap();
        for ordinal in 1..13 {
            let (unit,_)=staged.continuation_unit(ordinal,cap).unwrap();
            units.extend_from_slice(&unit);
        }
        if invalid {
            let mut bad=index.clone();
            bad[28..32].copy_from_slice(b"pssh");
            assert!(staged.push(2,&bad).is_err());
            assert!(staged.finish(&mut out).is_err());
            println!("single_body invalid_index parent=Rejected");
        } else {
            staged.push(2,&index).unwrap();
            let n=staged.finish(&mut out).unwrap();
            assert_eq!(&out[..n],full);
            let dir=PathBuf::from(env::args().nth(1).unwrap());
            fs::write(dir.join("units.mp4"),units).unwrap();
            fs::write(dir.join("whole.mp4"),[atlas.initialization(),&full].concat()).unwrap();
            println!("single_body pictures_at_prefix={ready} early=Ready parent=identical");
        }
    }
    for (label, tail) in [
        ("terminal", &[][..]),
        ("styp+sidx", suffix.as_slice()),
        ("extra_moof", duplicate.as_slice()),
    ] {
        let mut staged = atlas
            .progressive(&[main.len(), onboard.len(), fresh.len() + tail.len()], 1)
            .unwrap();
        staged.push(0, main).unwrap();
        staged.push(1, onboard).unwrap();
        let split = fresh.len() * 2 / 11;
        staged.push(2, &fresh[..split]).unwrap();
        let count = staged.pictures_prepared();
        assert!(count >= 9);
        let probe = staged.first_delivery_unit_diagnostic(cap, 0, 96 * 1800, 1800);
        if tail.is_empty() {
            assert!(probe.is_ok());
        } else {
            assert!(matches!(probe, Err(DeliveryError::SourceSuffixPending)));
        }
        staged.push(2, &fresh[split..]).unwrap();
        assert_eq!(staged.pictures_prepared(), 96);
        if !tail.is_empty() {
            assert!(matches!(
                staged.first_delivery_unit_diagnostic(cap, 0, 96 * 1800, 1800),
                Err(DeliveryError::SourceSuffixPending)
            ));
            if label == "extra_moof" {
                assert!(staged.push(2, tail).is_err());
                println!("{label} early=SourceSuffixPending all_pictures=SourceSuffixPending parent=Rejected");
                continue;
            }
            staged.push(2, tail).unwrap();
        }
        out.fill(0);
        let n = staged.finish(&mut out).unwrap();
        assert_eq!(full, &out[..n]);
        println!(
            "{label} pictures_at_prefix={count} early={} parent=identical",
            if tail.is_empty() {
                "Ready"
            } else {
                "SourceSuffixPending"
            }
        );
    }
}
