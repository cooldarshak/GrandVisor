#!/usr/bin/env bash
set -euo pipefail
if [[ $# != 7 ]]; then
  echo 'Expected mode selection worker stage output measured_source bundle' >&2
  exit 2
fi
mode=$1; selection=$2; worker=$3; stage=$4; output=$5; source=$6; bundle=$7
case "$mode" in
  campaign-tranche) runner=plan_i_tranche.py ;;
  campaign|campaign-pilot) runner=plan_i_campaign.py ;;
  *) echo "Invalid campaign worker mode: $mode" >&2; exit 2 ;;
esac
case "$stage" in
  priority_tv|priority_phone|breadth|repeat|endurance) ;;
  *) echo "Invalid campaign stage: $stage" >&2; exit 2 ;;
esac
[[ "$source" =~ ^[0-9a-f]{40}$ ]] || { echo 'Invalid measured source' >&2; exit 2; }
[[ -f "$selection" && -f "$bundle" ]] || { echo 'Missing selection or bundle' >&2; exit 2; }
mkdir -p "$output"
printf 'mode=%s\nworker=%s\nstage=%s\nsource=%s\nqualification=LAUNCH_DIAGNOSTIC_ONLY\n' "$mode" "$worker" "$stage" "$source" > "$output/worker-launch.txt"
script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
exec python3 "$script_dir/$runner" run "$selection" "$worker" "$stage" "$output" "$source" "$bundle"
