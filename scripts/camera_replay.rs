// Host differential test. Only fixture rows from CameraReplayTest enter this process.
#[allow(dead_code)]
#[path = "../native/architecture-g/src/camera_coordinator.rs"]
mod camera;
use std::io::{self, BufRead};
fn main() {
    let mut state = [0; camera::WORDS];
    for line in io::stdin().lock().lines() {
        let event: camera::Row = line.unwrap().split_whitespace()
            .map(|v| v.parse().unwrap()).collect::<Vec<_>>().try_into().unwrap();
        if event[0] == 1 && state[5] != 6 {
            state.fill(0);
        }
        let result = camera::apply(&mut state, &event);
        print!("{result}");
        for n in state {
            print!(" {n}");
        }
        println!();
    }
}
