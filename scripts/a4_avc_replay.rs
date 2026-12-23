//! Replay AVC_TS_V1 metadata from an exported diagnostic log on stdin.
//! This exercises the production SPS, PPS and GOP checks without network or video.
#[allow(dead_code)]
#[path = "../native/architecture-g/src/avc_fragment.rs"]
mod avc_fragment;
#[allow(dead_code)]
#[path = "../native/architecture-g/src/avc_interleave.rs"]
mod avc_interleave;
use std::io::{self, BufRead};

fn header(text: &str) -> Option<Vec<u8>> {
    if !text.is_ascii() || !(10..=8200).contains(&text.len()) || !text.len().is_multiple_of(2) {
        return None;
    }
    (0..text.len())
        .step_by(2)
        .map(|at| u8::from_str_radix(&text[at..at + 2], 16).ok())
        .collect()
}

fn nal(csd: &[u8]) -> Option<&[u8]> {
    csd.strip_prefix(&[0, 0, 0, 1])
        .or_else(|| csd.strip_prefix(&[0, 0, 1]))
}

fn replay(line: &str) -> Option<String> {
    let field = |name: &str| {
        line.split_ascii_whitespace()
            .filter_map(|x| x.split_once('='))
            .find_map(|(key, value)| (key == name).then_some(value))
    };
    let int = |name: &str| field(name)?.parse::<i64>().ok();
    let sps = header(field("sps")?)?;
    let pps = header(field("pps")?)?;
    let config = avc_interleave::transport_colour(&sps);
    let id = avc_interleave::sequence_parameter_id(nal(&sps)?, nal(&pps)?);
    let info = format!(
        "id={} camera={} segment={} vui={config:?} pps={id:?}",
        int("id")?,
        int("camera")?,
        int("segment")?
    );
    let frames = int("frames")?;
    if field("partial")? != "false" || !(2..=1024).contains(&frames) || int("tableCount")? != frames
    {
        return Some(format!("{info} timing=INCOMPLETE"));
    }
    let duration = int("durationUs")?;
    if !(8333 * frames..=1000000 * frames).contains(&duration) {
        return Some(format!("{info} timing=INVALID_CADENCE"));
    }
    let mut table = vec![1_000_000 * frames, 0, duration * frames, frames];
    for (i, row) in field("table")?.split(',').enumerate() {
        if i >= frames as usize {
            return None;
        }
        let mut values = row.split('/');
        let pts = values.next()?.parse::<i64>().ok()?;
        let size = values.next()?.parse::<i64>().ok()?;
        let flags = match values.next()? {
            "1" => 0,
            "0" => 65536,
            _ => return None,
        };
        if values.next().is_some() || size <= 0 || pts < 0 || pts >= duration {
            return None;
        }
        let slot = (pts * frames + duration / 2) / duration;
        let tolerance = if duration == 20000 * frames || duration == 40000 * frames || slot == 0 {
            0
        } else {
            13
        };
        if slot >= frames || (pts - (slot * duration + frames / 2) / frames).abs() > tolerance {
            return Some(format!("{info} timing=INVALID_CADENCE"));
        }
        let decode = i as i64 * duration;
        let stamp = slot * duration;
        table.extend([decode, stamp, duration, stamp - decode, flags, size]);
    }
    if table.len() != 4 + 6 * frames as usize {
        return None;
    }
    let decision = match avc_fragment::plan_transport(&table, &sps).as_deref() {
        Some([-1]) => "SPS_REJECTED".to_owned(),
        Some([-2, ..]) => "COLOUR_REJECTED".to_owned(),
        Some(_) if id.is_none() => "PPS_REJECTED".to_owned(),
        Some(plan) => format!(
            "PLANNED cadenceUs={} groups={} inferred={}",
            plan[0],
            (plan.len() - 3) / 3,
            plan.last()?
        ),
        None => "TIMING_REJECTED".to_owned(),
    };
    Some(format!("{info} result={decision}"))
}

fn main() -> io::Result<()> {
    let mut count = 0;
    for line in io::stdin().lock().lines() {
        let line = line?;
        if !line.starts_with("AVC_TS_V1 ") {
            continue;
        }
        count += 1;
        match replay(&line) {
            Some(summary) => println!("{summary}"),
            None => println!("record={count} missing or invalid header/timing data"),
        }
    }
    eprintln!("AVC transport records={count} (metadata only, no decoder or presentation test)");
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    const ENTRY: &str = "AVC_TS_V1 id=1 camera=3 segment=42 sps=00000001674d401ff607808bf780880000030008000003032078c189c0 pps=00000168ea83cb20 frames=2 partial=false tableCount=2 durationUs=40000 table=0/90/1,20000/10/0";
    #[test]
    fn planner_does_not_credit_a_truncated_log() {
        assert!(replay(ENTRY)
            .unwrap()
            .contains("PLANNED cadenceUs=20000 groups=1 inferred=1"));
        assert!(replay(&ENTRY.replace("tableCount=2", "tableCount=1"))
            .unwrap()
            .contains("INCOMPLETE"));
        assert!(replay(&ENTRY.replace("partial=false", "partial=true"))
            .unwrap()
            .contains("INCOMPLETE"));
        assert!(replay(&ENTRY.replace(",20000/10/0", "")).is_none());
        assert!(replay(&ENTRY.replace("20000/10/0", "0/10/0"))
            .unwrap()
            .contains("TIMING_REJECTED"));
    }
}
