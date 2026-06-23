#!/usr/bin/env bash
set -euo pipefail

app_dir="${HOME}/syncinput-server"
archive="${HOME}/syncinput-server-deploy.tar.gz"
env_file="${app_dir}/syncinput-server.env"
service_dir="${HOME}/.config/systemd/user"
service_file="${service_dir}/syncinput-server.service"

mkdir -p "${app_dir}/data" "${service_dir}"
tar -xzf "${archive}" -C "${app_dir}"

chmod 700 "${app_dir}"
chmod 755 \
  "${app_dir}/syncinput-server" \
  "${app_dir}/ws_smoke.py" \
  "${app_dir}/asset_smoke.py"

needs_token=0
if [ ! -s "${env_file}" ]; then
  needs_token=1
elif ! grep -q '^SYNCINPUT_TOKEN=.\+' "${env_file}"; then
  needs_token=1
fi

if [ "${needs_token}" -eq 1 ]; then
  if command -v openssl >/dev/null 2>&1; then
    token="$(openssl rand -hex 32)"
  else
    token="$(python3 -c 'import secrets; print(secrets.token_hex(32))')"
  fi
  umask 077
  {
    printf 'SYNCINPUT_BIND=0.0.0.0:8787\n'
    printf 'SYNCINPUT_DATA_DIR=%s/data\n' "${app_dir}"
    printf 'SYNCINPUT_TOKEN=%s\n' "${token}"
    printf 'RUST_LOG=syncinput_server=info\n'
  } > "${env_file}"
fi
chmod 600 "${env_file}"

cp "${app_dir}/syncinput-server.service" "${service_file}"

if systemctl --user daemon-reload \
  && systemctl --user enable --now syncinput-server.service; then
  echo "mode=systemd"
  systemctl --user --no-pager --full status syncinput-server.service | sed -n '1,18p'
else
  echo "mode=nohup"
  pkill -f "${app_dir}/syncinput-server" >/dev/null 2>&1 || true
  set -a
  # shellcheck disable=SC1090
  . "${env_file}"
  set +a
  nohup "${app_dir}/syncinput-server" > "${app_dir}/server.log" 2>&1 < /dev/null &
  sleep 1
  ps -ef | grep "${app_dir}/syncinput-server" | grep -v grep
fi
