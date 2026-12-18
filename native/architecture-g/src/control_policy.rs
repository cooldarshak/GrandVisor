//! A2 pure control decision parity. The current Android effect owner retains
//! all actual seek, decoder, audio, Cast and preference operations.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum Decision {
    Apply,
    NoChange,
    Stale,
    Invalid,
}

pub fn quality(previous: i32, target: i32, failed: bool) -> Decision {
    if previous == target && !failed {
        Decision::NoChange
    } else {
        Decision::Apply
    }
}
pub fn audio(still_owned: bool,exact_pending:bool) -> Decision {
    if !still_owned {Decision::Stale} else if exact_pending {Decision::NoChange} else {Decision::Apply}
}
pub fn cast_prepare(active:bool,replace:bool,busy:bool)->Decision{
    if active&&!replace||busy{Decision::NoChange}else{Decision::Apply}
}
pub fn speed(previous: f32, target: f32, remote: bool, strain_held: bool) -> Decision {
    if !target.is_finite() || target <= 0.0 {
        Decision::Invalid
    } else if previous == target && !remote && !strain_held {
        Decision::NoChange
    } else {
        Decision::Apply
    }
}
pub fn decoder(same_mode: bool, installed_exact: bool, force: bool, failed: bool) -> Decision {
    if same_mode && installed_exact && !force && !failed {
        Decision::NoChange
    } else {
        Decision::Apply
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn shared_kotlin_control_decision_vectors() {
        let data = include_str!("../../../app/src/test/resources/a2-control-decisions.csv");
        for line in data.lines().filter(|line| !line.starts_with('#')) {
            let v: Vec<_> = line.split(',').collect();
            let b = |i: usize| v[i] == "true";
            let actual = match v[0] {
                "quality" => quality(v[1].parse().unwrap(), v[2].parse().unwrap(), b(3)),
                "audio" => audio(b(1),b(2)),
                "cast" => cast_prepare(b(1),b(2),b(3)),
                "speed" => speed(v[1].parse().unwrap(), v[2].parse().unwrap(), b(3), b(4)),
                "decoder" => decoder(b(1), b(2), b(3), b(4)),
                _ => panic!("unknown vector {line}"),
            };
            let expected = match v[5] {
                "APPLY" => Decision::Apply,
                "NO_CHANGE" => Decision::NoChange,
                "STALE" => Decision::Stale,
                "INVALID" => Decision::Invalid,
                _ => panic!("unknown expected {line}"),
            };
            assert_eq!(actual, expected, "{line}");
        }
    }
}

/// Versioned scalar shadow wire. Flags are explicitly validated per opcode;
/// floats are exact IEEE-754 bits, never integer-cast approximate values.
pub fn wire_decision(version:i32,op:i32,a:i32,b:i32,flags:i32)->Option<i32>{
    if version!=1{return None;}
    let flag=|bit:i32|flags&bit!=0;
    let decision=match op {
        1 if flags&!1==0=>quality(a,b,flag(1)),
        2 if a==0&&b==0&&flags&!3==0=>audio(flag(1),flag(2)),
        3 if flags&!3==0=>speed(f32::from_bits(a as u32),f32::from_bits(b as u32),flag(1),flag(2)),
        4 if a==0&&b==0&&flags&!15==0=>decoder(flag(1),flag(2),flag(4),flag(8)),
        5 if a==0&&b==0&&flags&!7==0=>cast_prepare(flag(1),flag(2),flag(4)),
        // Layout flags preserve named, manually placed and arranging intents.
        // Explicit test modes always require their platform effects.
        6 if a>=0 && b>=0 && flags&!15==0=>quality(a,b,flags!=0),
        _=>return None,
    };
    Some(match decision{Decision::Apply=>1,Decision::NoChange=>2,Decision::Stale=>3,Decision::Invalid=>4})
}

#[cfg(test)]
#[test]
fn scalar_wire_rejects_unknown_version_flags_and_keeps_ieee_bits(){
    assert_eq!(wire_decision(2,1,0,0,0),None);
    assert_eq!(wire_decision(1,4,0,0,16),None);
    assert_eq!(wire_decision(1,2,1,0,1),None);
    assert_eq!(wire_decision(1,3,1.0f32.to_bits() as i32,f32::NAN.to_bits() as i32,0),Some(4));
    assert_eq!(wire_decision(1,3,1.0f32.to_bits() as i32,1.0f32.to_bits() as i32,0),Some(2));
}
