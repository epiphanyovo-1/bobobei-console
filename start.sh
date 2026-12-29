#!/usr/bin/env sh
# 首次运行会创建 .venv 并安装依赖；之后直接启动。
set -e
cd "$(dirname "$0")"

if [ ! -x ".venv/bin/python" ]; then
  echo "[setup] 创建虚拟环境并安装依赖..."
  python3 -m venv .venv
  .venv/bin/python -m pip install --upgrade pip --quiet
  .venv/bin/python -m pip install -r requirements.txt
fi

if [ "$#" -eq 0 ]; then
  exec .venv/bin/python run.py --open-browser
else
  exec .venv/bin/python run.py "$@"
fi
