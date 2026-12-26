import gzip

from flask import Flask, request
from flask_cors import CORS
from sqlalchemy import text
from werkzeug.middleware.proxy_fix import ProxyFix
from backend import config
from backend.app.extensions import db as db_ext
from backend.app.db.schema import ensure_sqlite_schema
from backend.app.api.routes import api_bp
from backend.app.api.system_routes import system_bp
from backend.app.api.library_routes import library_bp
from backend.app.api.libraries_routes import libraries_bp
from backend.app.api.history_routes import history_bp
from backend.app.api.storage_routes import storage_bp
from backend.app.api.player_routes import player_bp
from backend.app.api.homepage_routes import homepage_bp
from backend.app.api.auth_routes import auth_bp
from backend.app.api.docs_routes import docs_bp
from backend.app.api.mcp_routes import mcp_bp
from backend.app.security import is_user_management_enabled, personal_resource_view_user_id, require_api_token
from backend.app.services.mcp_service import initialize_mcp_config
from backend.app.services.users import bootstrap_admin


def create_app(config_overrides=None):
    app = Flask(__name__)
    app.config.from_object(config)
    if config_overrides:
        app.config.update(config_overrides)

    if app.config.get("USER_MANAGEMENT_ENABLED") and not app.config.get("SESSION_SECRET"):
        raise RuntimeError("CYBER_SESSION_SECRET is required when user management is enabled")

    if app.config.get("TRUST_PROXY_HEADERS"):
        app.wsgi_app = ProxyFix(
            app.wsgi_app,
            x_for=int(app.config.get("PROXY_FIX_X_FOR", 1) or 0),
            x_proto=int(app.config.get("PROXY_FIX_X_PROTO", 1) or 0),
            x_host=int(app.config.get("PROXY_FIX_X_HOST", 1) or 0),
            x_port=int(app.config.get("PROXY_FIX_X_PORT", 1) or 0),
            x_prefix=int(app.config.get("PROXY_FIX_X_PREFIX", 1) or 0),
        )

    app.secret_key = app.config.get("SECRET_KEY")
    app.config["SESSION_COOKIE_NAME"] = app.config.get("SESSION_COOKIE_NAME", "cyberstream_session")
    app.config["SESSION_COOKIE_HTTPONLY"] = app.config.get("SESSION_COOKIE_HTTPONLY", True)
    app.config["SESSION_COOKIE_SECURE"] = app.config.get("SESSION_COOKIE_SECURE", False)
    app.config["SESSION_COOKIE_SAMESITE"] = app.config.get("SESSION_COOKIE_SAMESITE", "Lax")
    app.config["PERMANENT_SESSION_LIFETIME"] = app.config.get("PERMANENT_SESSION_LIFETIME")

    @app.after_request
    def compress_catalog(response):
        if request.method != "GET" or request.endpoint not in {
            "homepage.get_homepage", "library.list_movies", "library.get_movie_detail",
            "library.get_movie_resources", "libraries.list_library_movies",
        } or response.status_code != 200 or not response.is_json or response.is_streamed:
            return response
        response.vary.add("Accept-Encoding")
        if ("Content-Encoding" not in response.headers and not response.cache_control.no_transform
                and (response.content_length or 0) >= 2048
                and request.accept_encodings.best_match(["gzip", "identity"]) == "gzip"):
            response.set_data(gzip.compress(response.get_data(), compresslevel=1, mtime=0))
            response.headers["Content-Encoding"] = "gzip"
        return response

    @app.after_request
    def vary_cors_origin(response):
        # Vary even without a match so caches keep granted and ungranted responses apart.
        response.vary.add("Origin")
        protected_media = is_user_management_enabled() and request.endpoint in {
            "library.get_movie_image_asset", "library.get_season_poster_asset",
            "player.stream_resource", "player.stream_resource_transcoded",
            "player.transcode_resource_audio", "player.get_resource_external_playback",
        }
        if request.method in {"GET", "HEAD"} and (protected_media or personal_resource_view_user_id() is not None):
            response.cache_control.public = None
            response.cache_control.private = True
            response.cache_control.no_store = True
        return response

    # Default to loopback and the explicit Tauri Origin; deployments can override.
    CORS(
        app,
        resources={r"/*": {"origins": app.config["CORS_ORIGINS"]}},
        supports_credentials=bool(app.config["CORS_SUPPORTS_CREDENTIALS"]),
        send_wildcard=False,
        always_send=False,
        vary_header=True,
    )

    # 使用重命名后的变量进行初始化，彻底避免 AttributeError
    db_ext.init_app(app)

    @app.route('/')
    @app.route('/api/v1/health')
    def health_check():
        from backend.app.utils.response import api_response
        try:
            db_ext.session.execute(text("SELECT 1")).scalar()
            database = {"status": "ok", "reason": "ok"}
            status = "up"
            http_status = 200
        except Exception as exc:  # noqa: BLE001 - health check must convert all DB failures to status data.
            app.logger.warning("Database health check failed: %s", exc)
            try:
                db_ext.session.rollback()
            except Exception:
                app.logger.debug("Database health rollback failed", exc_info=True)
            database = {"status": "down", "reason": "query_failed"}
            status = "degraded"
            http_status = 503

        return api_response(
            data={
                "status": status,
                "version": app.config.get("APP_VERSION", "unknown"),
                "database": database,
            },
            msg="Pong",
            http_status=http_status,
        )

    app.before_request(require_api_token)

    # 注册路由蓝图
    app.register_blueprint(api_bp)
    app.register_blueprint(system_bp)
    app.register_blueprint(library_bp)
    app.register_blueprint(libraries_bp)
    app.register_blueprint(history_bp)
    app.register_blueprint(storage_bp)
    app.register_blueprint(player_bp)
    app.register_blueprint(homepage_bp)
    app.register_blueprint(auth_bp)
    app.register_blueprint(docs_bp)
    app.register_blueprint(mcp_bp)

    # 初始化数据库表
    with app.app_context():
        ensure_sqlite_schema(db_ext.engine)
        db_ext.create_all()
        initialize_mcp_config()
        bootstrap_admin(app)

    return app
