// Host check of same-grid changes using the production clear HEVC writer.
use pitwall_g0::clear_atlas::{Atlas, Cell, Grid};
use std::{env, fs, path::PathBuf, time::Instant};

fn main() {
    let root = PathBuf::from(env::args().nth(1).unwrap());
    let mut config = None;
    let mut buffer = vec![0; 16 << 20];
    for (seq, ids) in [
        vec![0, 1, 2],
        vec![0, 1, 2, 5],
        vec![0, 3, 2],
        vec![0, 3, 2, 6],
        vec![10, 11, 12],
        vec![0, 11, 12],
        vec![10, 1, 2],
    ]
    .into_iter()
    .enumerate()
    {
        let get = |ext: &str| {
            ids.iter()
                .map(|i| fs::read(root.join(format!("{i}.{ext}"))).unwrap())
                .collect::<Vec<_>>()
        };
        let inits = get("init");
        let clips = get("frag");
        let initialization: Vec<_> = inits.iter().map(Vec::as_slice).collect();
        let payload: Vec<_> = clips.iter().map(Vec::as_slice).collect();
        let mut cells = vec![];
        for y in 0..4 {
            for x in 0..6 {
                cells.push(if x < 4 {
                    Cell {
                        feed: 0,
                        tile: y * 4 + x,
                    }
                } else if y < 2 && ids.len() == 4 {
                    Cell {
                        feed: 3,
                        tile: y * 2 + x - 4,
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
        let atlas = Atlas::new(&initialization, grid, 1).unwrap();
        if seq >= 4 {
            let result = atlas.write_fragment(&payload, 1, &mut buffer);
            println!(
                "main_ms={} onboard_ms={} writer={result:?}",
                if ids[0] == 10 { 480 } else { 1920 },
                if ids[1] == 11 { 480 } else { 1920 }
            );
            if seq == 4 {
                let n = result.unwrap();
                fs::write(
                    root.join("short-control.mp4"),
                    [atlas.initialization(), &buffer[..n]].concat(),
                )
                .unwrap();
            } else {
                assert!(result.is_err(), "re-evaluate mixed IDR support");
            }
            continue;
        }
        let init = atlas.initialization();
        let first = config.get_or_insert_with(|| init.to_vec());
        assert!(init == first.as_slice(), "configuration changed");
        let t = Instant::now();
        let bytes = atlas
            .write_fragment(&payload, seq as u32 + 1, &mut buffer)
            .unwrap();
        println!(
            "group={} resident={ids:?} write_us={} bytes={bytes}",
            seq + 1,
            t.elapsed().as_micros()
        );
        fs::write(
            root.join(format!("group{seq}.mp4")),
            [init, &buffer[..bytes]].concat(),
        )
        .unwrap();
    }
}
