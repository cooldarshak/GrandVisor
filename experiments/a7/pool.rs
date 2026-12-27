//! Host-only test of unmodified Rust clear-atlas composition on independent clips.
use pitwall_g0::clear_atlas::{Atlas, Cell, Grid};
use std::{env, fs, path::PathBuf, time::Instant};

fn main() {
    let dir = PathBuf::from(env::args().nth(1).unwrap());
    for n in [4usize, 8, 22, 25] {
        let (cols, rows) = match n {
            4 => (5, 4),
            8 => (6, 4),
            _ => (7, 6),
        };
        let get = |kind: &str| {
            (0..=n)
                .map(|i| fs::read(dir.join(format!("{i}.{kind}"))).unwrap())
                .collect::<Vec<_>>()
        };
        let init = get("init");
        let media = get("frag");
        let initial: Vec<_> = init.iter().map(Vec::as_slice).collect();
        let inputs: Vec<_> = media.iter().map(Vec::as_slice).collect();
        let mut cells = Vec::new();
        let mut cam = 0;
        for y in 0..rows {
            for x in 0..cols {
                cells.push(if x < 4 && y < 4 {
                    Cell {
                        feed: 0,
                        tile: y * 4 + x,
                    }
                } else {
                    cam += 1;
                    Cell {
                        feed: cam.min(n),
                        tile: 0,
                    }
                });
            }
        }
        let columns = vec![8; cols];
        let heights = vec![5; rows];
        let grid = Grid {
            width: 512 * cols as u32,
            height: 320 * rows as u32,
            columns: &columns,
            rows: &heights,
            cells: &cells,
            frame_rate: (50, 1),
        };
        let t = Instant::now();
        let result = Atlas::new(&initial, grid, 1);
        if n == 25 {
            let error = result.err().expect("Re-evaluate 26-input admission");
            assert_eq!(format!("{error:?}"), "Limit");
            println!("onboards=25 plus_main=1 native_decline={error:?}");
            continue;
        }
        let atlas = result.unwrap();
        let setup = t.elapsed().as_micros();
        let mut buf = vec![0; 32 << 20];
        let mut times = Vec::new();
        let mut bytes = 0;
        for _ in 0..11 {
            let start = Instant::now();
            bytes = atlas.write_fragment(&inputs, 1, &mut buf).unwrap();
            times.push(start.elapsed().as_micros());
        }
        times.sort_unstable();
        fs::write(
            dir.join(format!("out{n}.mp4")),
            [atlas.initialization(), &buf[..bytes]].concat(),
        )
        .unwrap();
        println!("onboards={n} plus_main=1 size={}x{} init_us={setup} compose_median_us={} max_us={} output_bytes={bytes}",
                 cols*512,rows*320,times[5],times[10]);
    }
}
