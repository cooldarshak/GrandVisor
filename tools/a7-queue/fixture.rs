// Compiled only in the throwaway host test crate. Feed the real Rust tile
// composer and dependency checker. No private service input is needed.
#[test]
fn camera_replacement_inputs() {
    use crate::bmff::Boxes;
    use crate::clear_atlas::{catch_up, Atlas, Cell, Grid};
    use crate::clear_cmaf::{self, Sample};
    use crate::cmaf_input::{Fragment, Initialization};
    use crate::hevc_parameters::Parameters;
    use std::fs;

    fn clip(n: usize) -> (Vec<u8>, Vec<u8>) {
        let all = fs::read(format!("clip{n}.mp4")).unwrap();
        let mark = Boxes::new(&all, 0)
            .map(Result::unwrap)
            .find(|b| b.kind == *b"moof")
            .unwrap()
            .offset;
        let init = Initialization::parse(&all[..mark]).unwrap();
        let fragment = Fragment::parse(&all[mark..], &init).unwrap();
        let shift = fragment.samples[0].composition_offset;
        let group: Vec<_> = fragment
            .samples
            .iter()
            .map(|s| Sample {
                data: s.bytes,
                duration: s.duration,
                cto: (s.composition_offset - shift) as i32,
                flags: s.flags,
            })
            .collect();
        assert_eq!(group.len(), 96);
        let mut canonical = vec![0; clear_cmaf::size(&group).unwrap()];
        clear_cmaf::write(init.track_id, 1, 0, &group, &mut canonical).unwrap();
        (all[..mark].to_vec(), canonical)
    }

    let sources: Vec<_> = (0..9).map(clip).collect();
    let cfg = Initialization::parse(&sources[0].0).unwrap().configuration;
    let prefix = Parameters::parse(cfg.parameter_sets()).unwrap().prefix;
    for (cols, rows) in [(2, 1), (3, 1), (3, 3)] {
        let tiles = cols * rows;
        fs::create_dir_all(tiles.to_string()).unwrap();
        // The 2 -> 3 transition changes the coded size. The other cases
        // add a tile in a repeated cell without changing the output format.
        for count in [tiles - 1, tiles] {
            let init: Vec<_> = sources[..count].iter().map(|s| s.0.as_slice()).collect();
            let fragments: Vec<_> = sources[..count].iter().map(|s| s.1.as_slice()).collect();
            let cols = if tiles == 3 && count == 2 { 2 } else { cols };
            let cells: Vec<_> = (0..cols * rows)
                .map(|i| Cell {
                    feed: i.min(count - 1),
                    tile: 0,
                })
                .collect();
            let grid = Grid {
                width: (256 * cols) as u32,
                height: (128 * rows) as u32,
                columns: &vec![prefix.width_in_ctbs; cols],
                rows: &vec![prefix.height_in_ctbs; rows],
                cells: &cells,
                frame_rate: (50, 1),
            };
            let atlas = Atlas::new_with_picture_options(&init, grid, 9, false, true).unwrap();
            let mut media = vec![0; 1 << 22];
            let size = atlas.write_fragment(&fragments, 1, &mut media).unwrap();
            media.truncate(size);
            let header = atlas.initialization();
            let file = format!("{tiles}/{}", if count == tiles { "new" } else { "old" });
            fs::write(format!("{file}.mp4"), [header, &media].concat()).unwrap();
            let init = Initialization::parse(header).unwrap();
            let mut binary = Vec::new();
            for bytes in init
                .configuration
                .parameter_sets()
                .into_iter()
                .chain([media.as_slice()])
            {
                binary.extend_from_slice(&(bytes.len() as i32).to_be_bytes());
                binary.extend_from_slice(bytes);
            }
            let words = catch_up::inspect(&mut media, 95, header);
            assert_ne!(words[0], -1);
            for word in words {
                binary.extend_from_slice(&word.to_be_bytes());
            }
            fs::write(format!("{file}.bin"), binary).unwrap();
        }
    }
}
