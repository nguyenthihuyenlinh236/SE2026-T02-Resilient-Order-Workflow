#!/usr/bin/env bash
# Local interactive demo only. No production activation.
set -euo pipefail
umask 077
cd "$(dirname "$0")/../.."
export XDG_STATE_HOME="${XDG_STATE_HOME:-$HOME/.local/state}"
export PYTHONDONTWRITEBYTECODE=1
opts=(--interactive --show-balance --unified)
action=${1:-status}
export ROW_DEMO_MODE=default
if [[ $action != reset && $# -gt 1 ]]; then
  [[ $# == 2 && $2 == --fast ]] || { echo "Expected action [--fast]"; exit 2; }
  export ROW_DEMO_MODE=fast
  opts+=(--fast)
fi
hp() { python3 -B tests/demo/hp1.py "$1" "${opts[@]}" "${@:2}"; }
case "$action" in
  login) exec python3 -B tests/demo/unified_session.py login ;;
  status|stop) hp "$action"; exit ;;
  reset)
    [[ ${2:-} == --confirm ]] || { echo 'reset --confirm sau khi kiểm tra cleanup'; exit 2; }
    hp reset --confirm
    exit ;;
  prepare|verify|start|export) ;;
  *) echo 'prepare | verify | start | login | status | stop | reset --confirm | export'; exit 2 ;;
esac
: "${ROW_INTERACTIVE_COMMIT:?Cần SHA đã đối chiếu}"
: "${ROW_INTERACTIVE_TREE:?Cần tree đã đối chiếu}"
export ROW_INTERACTIVE_DRIVER_SHA256=cfa74dc83c769c050054b84d192e0a22f7229269ebda38b66bfd7acd293610f7
export ROW_D01_TREE=dd5c1a1a29a64581f5b7c534e5f974a445c41160
[[ $(git rev-parse HEAD) == "$ROW_INTERACTIVE_COMMIT" ]]
[[ $(git rev-parse 'HEAD^{tree}') == "$ROW_INTERACTIVE_TREE" ]]
if [[ $action == export ]]; then
  exec python3 -B tests/demo/unified_session.py export
fi
git merge-base --is-ancestor origin/dev HEAD || { echo "Cần checkout tích hợp origin/dev"; exit 1; }
hp "$action"
if [[ $action == start ]]; then
  hp status
  python3 -B tests/demo/unified_session.py export
fi
