import argparse
import json
import os
import sys


def _load_env_from_data_dir():
    """冻结模式下从 %LOCALAPPDATA%\\CyberStream\\.env.local 加载环境变量。
    必须在 create_app() 之前调用，因为 backend.config 在导入期就读 os.getenv。

    源码 dev 模式不动 —— dev 用户惯于在仓库根放 .env.local，我们让现有
    的"导出环境变量再启动"流程继续工作；在 NAS 上由 systemd unit / docker
    -compose 注入 env，也用不到 dotenv。
    """
    if not getattr(sys, "frozen", False):
        return
    data_dir = os.path.join(
        os.environ.get("LOCALAPPDATA")
        or os.path.expanduser(r"~\\AppData\\Local"),
        "CyberStream",
    )
    env_path = os.path.join(data_dir, ".env.local")
    if not os.path.isfile(env_path):
        return
    try:
        from dotenv import load_dotenv
    except ImportError:
        # python-dotenv 不在依赖里时静默跳过；spec 已经声明依赖，正常分发
        # 不会走到这里。
        return
    load_dotenv(env_path, override=False)


def _create_app():
    try:
        from backend.app import create_app
    except ModuleNotFoundError as exc:
        if exc.name != "backend":
            raise
        current_dir = os.path.dirname(os.path.abspath(__file__))
        project_root = os.path.dirname(current_dir)
        if project_root not in sys.path:
            sys.path.insert(0, project_root)
        from backend.app import create_app
    return create_app()


def _runtime_port(frozen):
    raw = os.getenv("CYBER_PORT")
    if raw:
        try:
            value = int(str(raw).strip())
            if 1 <= value <= 65535:
                return value
        except (TypeError, ValueError):
            pass
    # 桌面单机模式 → 49152（IANA 动态/私有起点，冲突最少）；
    # 源码 dev 模式 → 5004（CLAUDE.md / docs / tests 全部基于这个端口）。
    return 49152 if frozen else 5004


def _runtime_host(frozen):
    explicit = os.getenv("CYBER_HOST")
    if explicit:
        return explicit
    # 打包成桌面应用时只对本机暴露；源码 dev 模式保持 0.0.0.0 方便手机/局域网测试。
    return "127.0.0.1" if frozen else "0.0.0.0"


def _parse_launch_args(frozen):
    parser = argparse.ArgumentParser(description="Start the CyberStream backend.", allow_abbrev=False)
    parser.add_argument("--host", default=_runtime_host(frozen), help="Override the listen address.")
    parser.add_argument("--port", type=int, default=_runtime_port(frozen), help="Override the listen port (1-65535).")
    parser.add_argument("--no-reloader", action="store_true", help="Run without a reloader process.")
    args, _ = parser.parse_known_args()
    if not 1 <= args.port <= 65535:
        parser.error("--port must be between 1 and 65535")
    return args


def _with_access_log(app):
    def logged_app(environ, start_response):
        def log_response(status, headers, exc_info=None):
            write = start_response(status, headers, exc_info)
            # Waitress keeps the original path and query string in REQUEST_URI.
            request_line = " ".join(
                environ[key] for key in ("REQUEST_METHOD", "REQUEST_URI", "SERVER_PROTOCOL")
            )
            status_code = status.split(" ", 1)[0]
            sys.stderr.write(f"{json.dumps(request_line)} {status_code}\n")
            sys.stderr.flush()
            return write

        return app(environ, log_response)

    return logged_app


def _serve(app, args, frozen):
    if not frozen and not args.no_reloader:
        app.run(debug=True, host=args.host, port=args.port)
        return

    try:
        from waitress import serve
    except ImportError:
        if frozen:
            raise
        app.run(debug=False, use_reloader=False, host=args.host, port=args.port)
        return

    if frozen:
        print(f"[cyber-backend] frozen runtime, serving on http://{args.host}:{args.port}", flush=True)
    wsgi_app = _with_access_log(app) if args.no_reloader else app
    serve(wsgi_app, host=args.host, port=args.port)


_load_env_from_data_dir()

if __name__ == "__main__":
    frozen = bool(getattr(sys, "frozen", False))
    launch_args = _parse_launch_args(frozen)
    app = _create_app()
    _serve(app, launch_args, frozen)
else:
    app = _create_app()
