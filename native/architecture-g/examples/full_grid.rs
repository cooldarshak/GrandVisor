//! Host-only HEVC exercise for tools/verify_full_grid.py. No network or Android credentials.
use pitwall_g0::clear_atlas::{Atlas, Cell, Grid};
use std::{env, fs, path::PathBuf};

fn main() {
    let root = PathBuf::from(env::args_os().nth(1).expect("fixture directory"));
    let read = |suffix: &str| -> Vec<Vec<u8>> {
        (0..23)
            .map(|i| fs::read(root.join(format!("feed-{i}{suffix}"))).unwrap())
            .collect()
    };
    let init = read("-init.mp4");
    let fragments: Vec<_> = (0..5).map(|i| read(&format!("-{i}.m4s"))).collect();
    let inputs: Vec<_> = init.iter().map(Vec::as_slice).collect();
    let mut bytes = vec![0; 8 << 20];
    for count in 1usize..=22 {
        // Four programme cells and one cell per hidden camera. Keep the
        // complete coded canvas, including the padding around visible crops.
        let (cols, rows) = (2..=6)
            .flat_map(|c| (2..=5).map(move |r| (c, r)))
            .filter(|(c, r)| c * r >= count + 4)
            .min_by_key(|(c, r)| c * r)
            .unwrap();
        let mut cells = vec![None; cols * rows];
        for y in 0..2 {
            for x in 0..2 {
                cells[y * cols + x] = Some(Cell {
                    feed: 0,
                    tile: y * 2 + x,
                });
            }
        }
        // Match the regular-grid planner. Establish new rows and columns
        // first, resolving ties in raster order, before repeating a filler.
        for feed in 1..=count {
            let slot = (0..cells.len())
                .filter(|&i| cells[i].is_none())
                .min_by_key(|i| {
                    usize::from(i % cols != feed + 1) + usize::from(i / cols != feed + 1)
                })
                .unwrap();
            cells[slot] = Some(Cell { feed, tile: 0 });
        }
        let cells: Vec<_> = cells
            .into_iter()
            .map(|cell| cell.unwrap_or(Cell { feed: 0, tile: 0 }))
            .collect();
        let grid = Grid {
            width: (640 * cols) as u32,
            height: (384 * rows) as u32,
            columns: &vec![10; cols],
            rows: &vec![6; rows],
            cells: &cells,
            frame_rate: (50, 1),
        };
        let atlas =
            Atlas::new_with_picture_options(&inputs[..=count], grid, 9, false, true).unwrap();
        let mut output = atlas.initialization().to_vec();
        for (index, group) in fragments.iter().enumerate() {
            let media: Vec<_> = group[..=count].iter().map(Vec::as_slice).collect();
            let n = atlas
                .write_fragment(&media, index as u32 + 1, &mut bytes)
                .unwrap();
            output.extend_from_slice(&bytes[..n]);
        }
        let n = output.len();
        fs::write(root.join(format!("grid-{count}.mp4")), output).unwrap();
        println!("cameras={count} cells={} bytes={n}", cells.len());
    }
}
