#!/bin/bash
set -euo pipefail

project_dir="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"

if [[ -z "${JAVA_HOME:-}" && -x /usr/libexec/java_home ]]; then
    JAVA_HOME="$(/usr/libexec/java_home -v 17)"
    export JAVA_HOME
fi

if [[ -n "${MY_AGENT_BIN_DIR:-}" ]]; then
    bin_dir="$MY_AGENT_BIN_DIR"
elif [[ -d /opt/homebrew/bin && -w /opt/homebrew/bin ]]; then
    bin_dir=/opt/homebrew/bin
else
    bin_dir="$HOME/.local/bin"
fi

cd -- "$project_dir"
./gradlew --no-daemon --console=plain installDist
mkdir -p -- "$bin_dir"
launcher="$bin_dir/my-agent"
expected="$(printf '#!/bin/bash\nexec %q "$@"\n' "$project_dir/scripts/my-agent")"
if [[ -e "$launcher" || -L "$launcher" ]]; then
    if [[ -L "$launcher" || ! -f "$launcher" || "$(cat -- "$launcher")" != "$expected" ]]; then
        printf 'Файл уже занят другой командой: %s\n' "$launcher" >&2
        exit 1
    fi
fi
printf '%s\n' "$expected" > "$launcher"
chmod +x "$launcher"
printf '\nУстановлено: %s\nЗапуск: my-agent\n' "$launcher"
case ":$PATH:" in
    *":$bin_dir:"*) ;;
    *) printf 'Добавьте в PATH (например, в ~/.zshrc): export PATH="%s:$PATH"\n' "$bin_dir" ;;
esac
