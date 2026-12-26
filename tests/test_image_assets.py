from __future__ import annotations

import shutil
import sys
import tempfile
import unittest
from unittest.mock import patch

import requests

from tests.path_cleaner_test_utils import PROJECT_ROOT

if str(PROJECT_ROOT) not in sys.path:
    sys.path.insert(0, str(PROJECT_ROOT))

from backend.app import create_app
from backend.app.extensions import db
from backend.app.models import Movie, MovieSeasonMetadata
from backend.app.security import _normal_user_can_access_route
from backend.app.services.image_assets import sync_movie_image_asset_to_cdn


JPEG_BYTES = b"\xff\xd8\xff\xe0poster-data\xff\xd9"
ALT_JPEG_BYTES = b"\xff\xd8\xff\xe0poster-data-refetched\xff\xd9"


class FakeImageResponse:
    def __init__(self, body=JPEG_BYTES, content_type="image/jpeg", status_code=200, headers=None):
        self.body = body
        self.status_code = status_code
        self.headers = {
            "Content-Type": content_type,
            "Content-Length": str(len(body)),
            **(headers or {}),
        }
        self.closed = False

    def raise_for_status(self):
        if self.status_code >= 400:
            raise requests.HTTPError(f"status {self.status_code}")

    def iter_content(self, chunk_size=65536):
        yield self.body

    def close(self):
        self.closed = True


class FakeCDNResponse:
    def __init__(self, payload=None, status_code=200, text=""):
        self.payload = payload or {}
        self.status_code = status_code
        self.text = text
        self.content = b"{}"

    def json(self):
        return self.payload


class MovieImageAssetTests(unittest.TestCase):
    def setUp(self):
        self.cache_dir = tempfile.mkdtemp(prefix="cyber-image-assets-")
        self.app = create_app({
            "TESTING": True,
            "SQLALCHEMY_DATABASE_URI": "sqlite:///:memory:",
            "CACHE_DIR": self.cache_dir,
            "TMDB_PROXIES": None,
        })
        self.ctx = self.app.app_context()
        self.ctx.push()
        db.drop_all()
        db.create_all()
        self.client = self.app.test_client()

    def tearDown(self):
        db.session.remove()
        db.drop_all()
        self.ctx.pop()
        shutil.rmtree(self.cache_dir, ignore_errors=True)

    def test_account_mode_serves_artwork_without_public_caching_or_upload(self):
        movie = self._movie()
        self.app.config.update(
            USER_MANAGEMENT_ENABLED=True, AUTH_ENABLED=True, API_TOKEN="test-token",
            IMAGE_ASSET_PUBLIC_BASE_URL="https://assets.example",
        )
        path = f"/api/v1/movies/{movie.id}/images/poster"
        auth = {"Authorization": "Bearer test-token"}
        self.assertEqual(401, self.client.get(path).status_code)
        with (
            patch("backend.app.services.image_assets.requests.Session.get", return_value=FakeImageResponse()) as fetch,
            patch("backend.app.services.image_assets.supercdn_auto_upload_images_enabled", return_value=True),
            patch("backend.app.services.image_assets.upload_file_to_supercdn") as upload,
        ):
            response = self.client.get(path, headers=auth)
            self.assertEqual(200, response.status_code)
            self.assertEqual(JPEG_BYTES, response.data)
            self.assertEqual("private, no-store", response.headers["Cache-Control"])
            revalidation = self.client.get(path, headers={"If-None-Match": response.headers["ETag"]})
            self.assertEqual(401, revalidation.status_code)
            fetch.assert_called_once()
            self.assertEqual("authenticated_image", sync_movie_image_asset_to_cdn(movie, "poster")["reason"])
            upload.assert_not_called()
        artwork = movie.to_simple_dict()["poster_asset_urls"]
        self.assertEqual(path, artwork["primary_url"])
        self.assertEqual([], artwork["fallback_urls"])

    def _movie(self, cover="https://image.tmdb.org/t/p/w500/poster.jpg", background_cover=None, scraper_source="TMDB"):
        movie = Movie(
            tmdb_id="movie/image-assets",
            title="Image Assets",
            original_title="Image Assets",
            year=2026,
            cover=cover,
            background_cover=background_cover,
            category=["科幻"],
            scraper_source=scraper_source,
        )
        db.session.add(movie)
        db.session.commit()
        return movie

    def test_movie_payload_exposes_backend_image_asset_urls(self):
        movie = self._movie(background_cover="https://image.tmdb.org/t/p/original/backdrop.jpg")

        list_response = self.client.get("/api/v1/movies?page_size=10")
        list_item = list_response.get_json()["data"]["items"][0]
        detail_response = self.client.get(f"/api/v1/movies/{movie.id}")
        detail = detail_response.get_json()["data"]

        self.assertEqual(f"/api/v1/movies/{movie.id}/images/poster", list_item["poster_asset_url"])
        self.assertEqual(f"/api/v1/movies/{movie.id}/images/poster", detail["poster_asset_url"])
        self.assertEqual(f"/api/v1/movies/{movie.id}/images/backdrop", detail["backdrop_asset_url"])
        self.assertEqual("local", list_item["poster_asset_urls"]["source"])
        self.assertEqual(
            ["https://image.tmdb.org/t/p/w500/poster.jpg"],
            list_item["poster_asset_fallback_urls"],
        )
        self.assertEqual(
            f"/api/v1/movies/{movie.id}/images/poster",
            list_item["poster_asset_urls"]["local_url"],
        )
        self.assertEqual(
            "https://image.tmdb.org/t/p/w500/poster.jpg",
            list_item["poster_asset_urls"]["original_url"],
        )
        self.assertEqual("tmdb", list_item["poster_source_info"]["provider"])
        self.assertEqual("external_metadata", list_item["poster_source_info"]["source_type"])
        self.assertEqual("cover", list_item["poster_source_info"]["field"])
        self.assertEqual("tmdb", detail["backdrop_source_info"]["provider"])
        self.assertEqual("background_cover", detail["backdrop_source_info"]["field"])

    def test_movie_payload_uses_configured_image_asset_public_base_url(self):
        movie = self._movie(background_cover="https://image.tmdb.org/t/p/original/backdrop.jpg")
        self.app.config["IMAGE_ASSET_PUBLIC_BASE_URL"] = "https://cdn.example.test/assets/"

        list_response = self.client.get("/api/v1/movies?page_size=10")
        list_item = list_response.get_json()["data"]["items"][0]
        detail_response = self.client.get(f"/api/v1/movies/{movie.id}")
        detail = detail_response.get_json()["data"]
        status_response = self.client.get(f"/api/v1/movies/{movie.id}/images/status?kind=poster")
        status_item = status_response.get_json()["data"]["items"][0]

        self.assertEqual(
            f"https://cdn.example.test/assets/api/v1/movies/{movie.id}/images/poster",
            list_item["poster_asset_url"],
        )
        self.assertEqual(
            f"https://cdn.example.test/assets/api/v1/movies/{movie.id}/images/poster",
            detail["poster_asset_url"],
        )
        self.assertEqual(
            f"https://cdn.example.test/assets/api/v1/movies/{movie.id}/images/backdrop",
            detail["backdrop_asset_url"],
        )
        self.assertEqual(
            f"https://cdn.example.test/assets/api/v1/movies/{movie.id}/images/poster",
            status_item["asset_url"],
        )
        self.assertEqual(
            ["https://image.tmdb.org/t/p/w500/poster.jpg"],
            status_item["fallback_urls"],
        )
        self.assertEqual(
            f"https://cdn.example.test/assets/api/v1/movies/{movie.id}/images/poster",
            status_item["asset_urls"]["local_url"],
        )
        self.assertEqual("tmdb", status_item["source_info"]["provider"])

    def test_movie_payload_marks_locked_image_field_as_manual_source(self):
        movie = self._movie(cover="https://image.tmdb.org/t/p/w500/manual-poster.jpg")
        movie.set_locked_fields(["cover"])
        db.session.commit()

        detail_response = self.client.get(f"/api/v1/movies/{movie.id}")
        detail = detail_response.get_json()["data"]

        self.assertEqual("manual", detail["poster_source_info"]["provider"])
        self.assertEqual("manual_override", detail["poster_source_info"]["source_type"])
        self.assertTrue(detail["poster_source_info"]["locked"])
        self.assertIn("metadata_field_locked", detail["poster_source_info"]["evidence"])

    @patch("backend.app.services.image_assets.requests.Session.get")
    def test_movie_image_endpoint_fetches_and_reuses_cached_poster(self, mock_get):
        movie = self._movie()
        mock_get.return_value = FakeImageResponse(body=JPEG_BYTES, content_type="image/jpeg")

        first = self.client.get(f"/api/v1/movies/{movie.id}/images/poster")
        second = self.client.get(f"/api/v1/movies/{movie.id}/images/poster")

        self.assertEqual(200, first.status_code)
        self.assertEqual(JPEG_BYTES, first.data)
        self.assertEqual("miss", first.headers.get("X-Cyber-Image-Cache"))
        self.assertEqual(200, second.status_code)
        self.assertEqual(JPEG_BYTES, second.data)
        self.assertEqual("hit", second.headers.get("X-Cyber-Image-Cache"))
        self.assertEqual(1, mock_get.call_count)
        first.close()
        second.close()

    @patch("backend.app.services.image_assets.requests.Session.get", autospec=True)
    def test_season_poster_endpoint_is_public_and_caches_each_season_independently(self, mock_get):
        movie = self._movie()
        season_1_url = "https://image.tmdb.org/t/p/w500/season-1.jpg"
        season_2_url = "https://image.tmdb.org/t/p/w500/season-2.jpg"
        db.session.add_all([
            MovieSeasonMetadata(movie_id=movie.id, season=1, poster=season_1_url),
            MovieSeasonMetadata(movie_id=movie.id, season=2, poster=season_2_url),
        ])
        db.session.commit()
        proxies = {"https": "http://proxy.example.test:8080"}
        self.app.config.update(
            AUTH_ENABLED=True, API_TOKEN="test-token", USER_MANAGEMENT_ENABLED=False,
            AUTH_EXEMPT_MEDIA_GET=True, TMDB_PROXIES=proxies, IMAGE_ASSET_CACHE_MAX_AGE_SECONDS=123,
        )
        series_path = f"/api/v1/movies/{movie.id}/images/poster"
        season_1_path = f"/api/v1/movies/{movie.id}/seasons/1/images/poster"
        season_2_path = f"/api/v1/movies/{movie.id}/seasons/2/images/poster"
        series_bytes = b"\xff\xd8\xffseries-poster\xff\xd9"
        mock_get.side_effect = [
            FakeImageResponse(JPEG_BYTES),
            FakeImageResponse(ALT_JPEG_BYTES),
            FakeImageResponse(series_bytes),
            FakeImageResponse(ALT_JPEG_BYTES),
            requests.ConnectionError("unavailable"),
        ]

        self.assertEqual(401, self.client.get("/api/v1/movies").status_code)
        with self.app.test_request_context(season_1_path, method="GET"):
            self.assertTrue(_normal_user_can_access_route())

        with self.client.get(season_1_path) as response:
            self.assertEqual(200, response.status_code)
            self.assertEqual(JPEG_BYTES, response.data)
            self.assertEqual("image/jpeg", response.mimetype)
            self.assertEqual("miss", response.headers["X-Cyber-Image-Cache"])
            self.assertEqual("public, max-age=123", response.headers["Cache-Control"])
            etag = response.headers["ETag"]
        for path, body in [(season_2_path, ALT_JPEG_BYTES), (series_path, series_bytes)]:
            with self.client.get(path) as response:
                self.assertEqual(body, response.data)
                self.assertEqual("miss", response.headers["X-Cyber-Image-Cache"])
        with self.client.get(season_1_path, headers={"If-None-Match": etag}) as response:
            self.assertEqual(304, response.status_code)
            self.assertEqual("hit", response.headers["X-Cyber-Image-Cache"])
        with self.client.get(f"{season_1_path}?refresh=1") as response:
            self.assertEqual(ALT_JPEG_BYTES, response.data)
            self.assertEqual("refresh", response.headers["X-Cyber-Image-Cache"])
        with self.client.get(f"{season_2_path}?refresh=1") as response:
            self.assertEqual(ALT_JPEG_BYTES, response.data)
            self.assertEqual("stale", response.headers["X-Cyber-Image-Cache"])

        self.assertEqual(
            [season_1_url, season_2_url, movie.cover, season_1_url, season_2_url],
            [call.args[1] for call in mock_get.call_args_list],
        )
        for call in mock_get.call_args_list:
            self.assertFalse(call.args[0].trust_env)
            self.assertEqual(proxies, call.kwargs["proxies"])

    @patch("backend.app.services.image_assets.requests.Session.get")
    def test_season_poster_endpoint_redirects_after_validation_failure_without_cache(self, mock_get):
        movie = self._movie()
        season_url = "https://image.tmdb.org/t/p/w500/season-2.jpg"
        db.session.add(MovieSeasonMetadata(movie_id=movie.id, season=2, poster=season_url))
        db.session.commit()
        base = f"/api/v1/movies/{movie.id}/seasons"
        self.app.config["IMAGE_ASSET_MAX_BYTES"] = len(JPEG_BYTES)
        mock_get.side_effect = [
            FakeImageResponse(b"not an image"),
            FakeImageResponse(ALT_JPEG_BYTES),
        ]

        self.assertEqual(404, self.client.get(f"{base}/1/images/poster").status_code)
        for error_code in ["50283", "50281"]:
            response = self.client.get(f"{base}/2/images/poster")
            self.assertEqual(302, response.status_code)
            self.assertEqual(season_url, response.headers["Location"])
            self.assertEqual("private, max-age=60", response.headers["Cache-Control"])
            self.assertEqual("fallback_original", response.headers["X-Cyber-Image-Cache"])
            self.assertEqual(error_code, response.headers["X-Cyber-Image-Error-Code"])
        self.assertEqual(2, mock_get.call_count)

    @patch("backend.app.services.image_assets.requests.Session.get")
    def test_movie_image_endpoint_follows_valid_relative_redirect(self, mock_get):
        movie = self._movie()
        redirect_response = FakeImageResponse(
            status_code=302,
            headers={"Location": "poster-final.jpg"},
        )
        mock_get.side_effect = [
            redirect_response,
            FakeImageResponse(body=JPEG_BYTES, content_type="image/jpeg"),
        ]

        response = self.client.get(f"/api/v1/movies/{movie.id}/images/poster")

        self.assertEqual(200, response.status_code)
        self.assertEqual(JPEG_BYTES, response.data)
        self.assertTrue(redirect_response.closed)
        self.assertEqual(2, mock_get.call_count)
        self.assertEqual(
            "https://image.tmdb.org/t/p/w500/poster-final.jpg",
            mock_get.call_args_list[1].args[0],
        )
        self.assertFalse(mock_get.call_args_list[0].kwargs["allow_redirects"])
        self.assertFalse(mock_get.call_args_list[1].kwargs["allow_redirects"])
        response.close()

    @patch("backend.app.services.image_assets.requests.Session.get")
    def test_movie_image_endpoint_blocks_redirect_to_private_host(self, mock_get):
        movie = self._movie()
        redirect_response = FakeImageResponse(
            status_code=302,
            headers={"Location": "http://127.0.0.1/internal/poster.jpg"},
        )
        mock_get.return_value = redirect_response

        response = self.client.get(f"/api/v1/movies/{movie.id}/images/poster")

        self.assertEqual(400, response.status_code)
        self.assertEqual(40081, response.get_json()["code"])
        self.assertTrue(redirect_response.closed)
        self.assertEqual(1, mock_get.call_count)

    @patch("backend.app.services.image_assets.requests.Session.get")
    def test_movie_image_endpoint_blocks_private_source_before_request(self, mock_get):
        movie = self._movie(cover="http://127.0.0.1/internal/poster.jpg")

        response = self.client.get(f"/api/v1/movies/{movie.id}/images/poster")

        self.assertEqual(400, response.status_code)
        self.assertEqual(40081, response.get_json()["code"])
        mock_get.assert_not_called()

    @patch("backend.app.services.image_assets.requests.Session.get")
    def test_movie_image_endpoint_blocks_localhost_with_trailing_dot(self, mock_get):
        movie = self._movie(cover="http://localhost./internal/poster.jpg")

        response = self.client.get(f"/api/v1/movies/{movie.id}/images/poster")

        self.assertEqual(400, response.status_code)
        self.assertEqual(40081, response.get_json()["code"])
        mock_get.assert_not_called()

    @patch("backend.app.services.image_assets.requests.Session.get")
    def test_movie_image_endpoint_blocks_legacy_ipv4_loopback_source(self, mock_get):
        movie = self._movie(cover="http://2130706433/internal/poster.jpg")

        response = self.client.get(f"/api/v1/movies/{movie.id}/images/poster")

        self.assertEqual(400, response.status_code)
        self.assertEqual(40081, response.get_json()["code"])
        mock_get.assert_not_called()

    @patch("backend.app.services.image_assets.requests.Session.get")
    def test_movie_image_preload_reports_blocked_private_redirect(self, mock_get):
        movie = self._movie()
        mock_get.return_value = FakeImageResponse(
            status_code=302,
            headers={"Location": "http://169.254.169.254/latest/meta-data/"},
        )

        response = self.client.post(
            "/api/v1/images/preload",
            json={"movie_ids": [movie.id], "kinds": ["poster"]},
        )
        item = response.get_json()["data"]["items"][0]

        self.assertEqual(200, response.status_code)
        self.assertEqual("failed", item["status"])
        self.assertEqual("fetch_failed", item["reason"])
        self.assertEqual(40081, item["error"]["code"])
        self.assertEqual(1, mock_get.call_count)

    @patch("backend.app.services.image_assets.requests.Session.get")
    def test_movie_image_preload_enforces_redirect_limit(self, mock_get):
        movie = self._movie()
        self.app.config["IMAGE_ASSET_MAX_REDIRECTS"] = 1
        responses = [
            FakeImageResponse(status_code=302, headers={"Location": "first.jpg"}),
            FakeImageResponse(status_code=302, headers={"Location": "second.jpg"}),
        ]
        mock_get.side_effect = responses

        response = self.client.post(
            "/api/v1/images/preload",
            json={"movie_ids": [movie.id], "kinds": ["poster"]},
        )
        item = response.get_json()["data"]["items"][0]

        self.assertEqual(200, response.status_code)
        self.assertEqual("failed", item["status"])
        self.assertEqual(50284, item["error"]["code"])
        self.assertEqual(2, mock_get.call_count)
        self.assertTrue(all(item.closed for item in responses))

    @patch("backend.app.services.image_assets.requests.Session.get")
    def test_movie_image_status_reports_cache_state(self, mock_get):
        movie = self._movie(background_cover="")
        mock_get.return_value = FakeImageResponse(body=JPEG_BYTES, content_type="image/jpeg")

        before = self.client.get(f"/api/v1/movies/{movie.id}/images/status")
        before_items = {
            item["kind"]: item
            for item in before.get_json()["data"]["items"]
        }
        self.assertEqual("missing", before_items["poster"]["cache_state"])
        self.assertFalse(before_items["poster"]["cached"])
        self.assertEqual("missing_source", before_items["backdrop"]["cache_state"])

        fetched = self.client.get(f"/api/v1/movies/{movie.id}/images/poster")
        self.assertEqual(200, fetched.status_code)

        after = self.client.get(f"/api/v1/movies/{movie.id}/images/status?kind=poster")
        after_items = after.get_json()["data"]["items"]
        self.assertEqual(1, len(after_items))
        self.assertEqual("cached", after_items[0]["cache_state"])
        self.assertTrue(after_items[0]["cached"])
        self.assertEqual("tmdb", after_items[0]["source_info"]["provider"])
        self.assertEqual("poster.jpg", after_items[0]["cache"]["filename"])
        self.assertEqual("tmdb", after_items[0]["cache"]["source_info"]["provider"])
        fetched.close()

    @patch("backend.app.services.image_assets.requests.Session.get")
    def test_movie_image_preload_fetches_available_images_and_skips_missing_sources(self, mock_get):
        movie = self._movie(background_cover="")
        mock_get.return_value = FakeImageResponse(body=JPEG_BYTES, content_type="image/jpeg")

        response = self.client.post(
            "/api/v1/images/preload",
            json={
                "movie_ids": [movie.id],
                "kinds": ["poster", "backdrop"],
            },
        )
        payload = response.get_json()
        items = {(item["movie_id"], item["kind"]): item for item in payload["data"]["items"]}

        self.assertEqual(200, response.status_code)
        self.assertEqual(1, payload["data"]["summary"]["cached"])
        self.assertEqual(1, payload["data"]["summary"]["skipped"])
        self.assertEqual("cached", items[(movie.id, "poster")]["status"])
        self.assertEqual("miss", items[(movie.id, "poster")]["reason"])
        self.assertEqual("skipped", items[(movie.id, "backdrop")]["status"])
        self.assertEqual("missing_source", items[(movie.id, "backdrop")]["reason"])
        self.assertEqual(1, mock_get.call_count)

    @patch("backend.app.services.image_assets.requests.Session.get")
    def test_movie_image_preload_accepts_string_false_refresh(self, mock_get):
        movie = self._movie()
        mock_get.return_value = FakeImageResponse(body=JPEG_BYTES, content_type="image/jpeg")

        first = self.client.post(
            "/api/v1/images/preload",
            json={"movie_ids": [movie.id], "kinds": ["poster"]},
        )
        second = self.client.post(
            "/api/v1/images/preload",
            json={"movie_ids": [movie.id], "kinds": ["poster"], "refresh": "false"},
        )

        self.assertEqual("miss", first.get_json()["data"]["items"][0]["reason"])
        self.assertEqual("hit", second.get_json()["data"]["items"][0]["reason"])
        self.assertEqual(1, mock_get.call_count)

    def test_movie_image_preload_reports_missing_movie(self):
        response = self.client.post(
            "/api/v1/images/preload",
            json={
                "movie_ids": ["00000000-0000-0000-0000-000000000000"],
                "kinds": ["poster"],
            },
        )
        payload = response.get_json()

        self.assertEqual(200, response.status_code)
        self.assertEqual(1, payload["data"]["summary"]["failed"])
        self.assertEqual("movie_not_found", payload["data"]["items"][0]["reason"])

    def test_movie_image_preload_rejects_unsupported_kind(self):
        response = self.client.post(
            "/api/v1/images/preload",
            json={
                "movie_ids": ["00000000-0000-0000-0000-000000000000"],
                "kinds": ["logo"],
            },
        )
        payload = response.get_json()

        self.assertEqual(400, response.status_code)
        self.assertEqual(40082, payload["code"])

    @patch("backend.app.services.image_assets.requests.Session.get")
    def test_movie_image_refresh_plans_cdn_purge_and_preloads(self, mock_get):
        movie = self._movie()
        self.app.config["IMAGE_ASSET_PUBLIC_BASE_URL"] = "https://cdn.example.test"
        mock_get.return_value = FakeImageResponse(body=JPEG_BYTES, content_type="image/jpeg")

        response = self.client.post(
            "/api/v1/images/refresh",
            json={
                "movie_ids": [movie.id],
                "kinds": ["poster"],
            },
        )
        payload = response.get_json()
        data = payload["data"]
        item = data["items"][0]

        self.assertEqual(200, response.status_code)
        self.assertEqual(1, data["summary"]["refreshed"])
        self.assertEqual("refreshed", item["status"])
        self.assertEqual("miss", item["reason"])
        self.assertEqual("planned", item["purge"]["status"])
        self.assertEqual("cdn_provider_not_configured", item["purge"]["reason"])
        self.assertEqual(
            [f"https://cdn.example.test/api/v1/movies/{movie.id}/images/poster"],
            item["purge"]["urls"],
        )
        self.assertEqual("cached", item["preload"]["status"])
        self.assertEqual("cached", item["after"]["cache_state"])
        self.assertEqual(1, mock_get.call_count)

    @patch("backend.app.services.image_assets.requests.Session.get")
    @patch("backend.app.services.cdn_assets.requests.get")
    @patch("backend.app.services.cdn_assets.requests.request")
    def test_movie_image_refresh_uploads_to_supercdn_china_all_bucket(
        self, mock_cdn_request, mock_bucket_get, mock_image_get,
    ):
        movie = self._movie()
        self.app.config.update({
            "CDN_PROVIDER": "supercdn",
            "SUPERCDN_ENABLED": True,
            "SUPERCDN_URL": "https://qwk.ccwu.cc",
            "SUPERCDN_TOKEN": "root-token",
            "SUPERCDN_BUCKET": "cyberstream-cn-assets",
            "SUPERCDN_ROUTE_PROFILE": "china_all",
            "SUPERCDN_AUTO_CREATE_BUCKET": True,
            "SUPERCDN_AUTO_UPLOAD_IMAGES": True,
            "SUPERCDN_SERVE_ASSET_URLS": True,
            "SUPERCDN_WARMUP_AFTER_UPLOAD": False,
            "TMDB_PROXIES": None,
        })

        proxy = "http://127.0.0.1:17890"
        self.app.config["SUPERCDN_PROXY_URL"] = proxy
        expected_proxies = {"http": proxy, "https": proxy}

        def image_get(url, **kwargs):
            self.assertEqual(movie.cover, url)
            self.assertIsNone(kwargs["proxies"])
            return FakeImageResponse()

        def bucket_get(url, **kwargs):
            self.assertEqual("https://qwk.ccwu.cc/api/v1/asset-buckets/cyberstream-cn-assets", url)
            self.assertEqual(expected_proxies, kwargs["proxies"])
            return FakeCDNResponse(status_code=404, text="not found")

        mock_image_get.side_effect = image_get
        mock_bucket_get.side_effect = bucket_get

        def cdn_request(method, url, **kwargs):
            self.assertEqual(kwargs["proxies"], expected_proxies)
            if url.endswith("/api/v1/asset-buckets"):
                self.assertEqual("china_all", kwargs["json"]["route_profile"])
                self.assertEqual("cyberstream-cn-assets", kwargs["json"]["slug"])
                self.assertEqual(["image", "document"], kwargs["json"]["allowed_types"])
                return FakeCDNResponse({
                    "slug": "cyberstream-cn-assets",
                    "route_profile": "china_all",
                }, status_code=201)

            self.assertIn("/api/v1/asset-buckets/cyberstream-cn-assets/objects", url)
            logical_path = kwargs["data"]["path"]
            self.assertTrue(logical_path.startswith(f"images/movies/{movie.id}/poster/"))
            self.assertEqual("image", kwargs["data"]["asset_type"])
            return FakeCDNResponse({
                "bucket": "cyberstream-cn-assets",
                "url": f"/a/cyberstream-cn-assets/{logical_path}",
                "public_url": f"https://qwk.ccwu.cc/a/cyberstream-cn-assets/{logical_path}",
                "urls": [f"https://qwk.ccwu.cc/a/cyberstream-cn-assets/{logical_path}"],
            }, status_code=201)

        mock_cdn_request.side_effect = cdn_request

        response = self.client.post(
            "/api/v1/images/refresh",
            json={
                "movie_ids": [movie.id],
                "kinds": ["poster"],
                "purge": False,
            },
        )
        item = response.get_json()["data"]["items"][0]

        self.assertEqual(200, response.status_code)
        self.assertEqual("refreshed", item["status"])
        self.assertEqual("cached", item["cdn"]["status"])
        self.assertEqual("uploaded", item["after"]["cdn"]["status"])
        self.assertEqual("cyberstream-cn-assets", item["after"]["cdn"]["bucket"])
        self.assertEqual("china_all", item["after"]["cdn"]["route_profile"])
        self.assertTrue(item["after"]["asset_url"].startswith("https://qwk.ccwu.cc/a/cyberstream-cn-assets/"))
        self.assertEqual("cdn", item["after"]["asset_urls"]["source"])
        self.assertEqual(
            [
                f"/api/v1/movies/{movie.id}/images/poster",
                "https://image.tmdb.org/t/p/w500/poster.jpg",
            ],
            item["after"]["fallback_urls"],
        )
        self.assertEqual({"cached": 1}, response.get_json()["data"]["summary"]["cdn_status_counts"])
        self.assertEqual(1, mock_image_get.call_count)
        self.assertEqual(1, mock_bucket_get.call_count)
        self.assertEqual(2, mock_cdn_request.call_count)

    @patch("backend.app.services.image_assets.requests.Session.get")
    def test_movie_image_refresh_can_clear_local_cache_before_preload(self, mock_get):
        movie = self._movie()
        mock_get.side_effect = [
            FakeImageResponse(body=JPEG_BYTES, content_type="image/jpeg"),
            FakeImageResponse(body=ALT_JPEG_BYTES, content_type="image/jpeg"),
        ]

        first = self.client.get(f"/api/v1/movies/{movie.id}/images/poster")
        self.assertEqual(200, first.status_code)
        first.close()

        response = self.client.post(
            "/api/v1/images/refresh",
            json={
                "movie_ids": [movie.id],
                "kinds": ["poster"],
                "clear_cache": True,
            },
        )
        item = response.get_json()["data"]["items"][0]
        refetched = self.client.get(f"/api/v1/movies/{movie.id}/images/poster")

        self.assertEqual(200, response.status_code)
        self.assertEqual("refreshed", item["status"])
        self.assertEqual("cleared", item["clear_cache"]["status"])
        self.assertEqual("cached", item["preload"]["status"])
        self.assertEqual("missing", item["clear_cache"]["after"]["cache_state"])
        self.assertEqual("cached", item["after"]["cache_state"])
        self.assertEqual(200, refetched.status_code)
        self.assertEqual(ALT_JPEG_BYTES, refetched.data)
        self.assertEqual("hit", refetched.headers.get("X-Cyber-Image-Cache"))
        self.assertEqual(2, mock_get.call_count)
        refetched.close()

    def test_movie_image_refresh_reports_missing_movie(self):
        response = self.client.post(
            "/api/v1/images/refresh",
            json={
                "movie_ids": ["00000000-0000-0000-0000-000000000000"],
                "kinds": ["poster"],
            },
        )
        payload = response.get_json()

        self.assertEqual(200, response.status_code)
        self.assertEqual(1, payload["data"]["summary"]["failed"])
        self.assertEqual("movie_not_found", payload["data"]["items"][0]["reason"])

    def test_movie_image_refresh_rejects_unsupported_kind(self):
        response = self.client.post(
            "/api/v1/images/refresh",
            json={
                "movie_ids": ["00000000-0000-0000-0000-000000000000"],
                "kinds": ["logo"],
            },
        )
        payload = response.get_json()

        self.assertEqual(400, response.status_code)
        self.assertEqual(40082, payload["code"])

    @patch("backend.app.services.image_assets.requests.Session.get")
    def test_movie_image_cache_delete_clears_local_cache(self, mock_get):
        movie = self._movie()
        mock_get.side_effect = [
            FakeImageResponse(body=JPEG_BYTES, content_type="image/jpeg"),
            FakeImageResponse(body=ALT_JPEG_BYTES, content_type="image/jpeg"),
        ]

        first = self.client.get(f"/api/v1/movies/{movie.id}/images/poster")
        self.assertEqual(200, first.status_code)
        first.close()

        response = self.client.delete(f"/api/v1/movies/{movie.id}/images/poster")
        payload = response.get_json()
        data = payload["data"]

        self.assertEqual(200, response.status_code)
        self.assertEqual("cleared", data["status"])
        self.assertEqual("poster", data["kind"])
        self.assertTrue(data["deleted_metadata"])
        self.assertEqual(["poster.jpg"], [item["filename"] for item in data["deleted_files"]])
        self.assertTrue(data["deleted_files"][0]["relative_path"].endswith(f"{movie.id}/poster.jpg"))
        self.assertEqual("cached", data["before"]["cache_state"])
        self.assertEqual("missing", data["after"]["cache_state"])

        status = self.client.get(f"/api/v1/movies/{movie.id}/images/status?kind=poster")
        status_item = status.get_json()["data"]["items"][0]
        self.assertEqual("missing", status_item["cache_state"])

        refetched = self.client.get(f"/api/v1/movies/{movie.id}/images/poster")
        self.assertEqual(200, refetched.status_code)
        self.assertEqual(ALT_JPEG_BYTES, refetched.data)
        self.assertEqual("miss", refetched.headers.get("X-Cyber-Image-Cache"))
        self.assertEqual(2, mock_get.call_count)
        refetched.close()

    def test_movie_image_cache_delete_reports_missing_when_no_cache(self):
        movie = self._movie()

        response = self.client.delete(f"/api/v1/movies/{movie.id}/images/poster")
        payload = response.get_json()
        data = payload["data"]

        self.assertEqual(200, response.status_code)
        self.assertEqual("missing", data["status"])
        self.assertEqual([], data["deleted_files"])
        self.assertFalse(data["deleted_metadata"])
        self.assertEqual("missing", data["before"]["cache_state"])
        self.assertEqual("missing", data["after"]["cache_state"])

    def test_movie_image_cache_delete_rejects_unsupported_kind(self):
        movie = self._movie()

        response = self.client.delete(f"/api/v1/movies/{movie.id}/images/logo")
        payload = response.get_json()

        self.assertEqual(400, response.status_code)
        self.assertEqual(40082, payload["code"])

    @patch("backend.app.services.image_assets.requests.Session.get")
    def test_movie_image_endpoint_serves_stale_cache_when_refresh_fails(self, mock_get):
        movie = self._movie()
        mock_get.return_value = FakeImageResponse(body=JPEG_BYTES, content_type="image/jpeg")

        first = self.client.get(f"/api/v1/movies/{movie.id}/images/poster")
        self.assertEqual(200, first.status_code)

        mock_get.side_effect = requests.RequestException("network down")
        refresh = self.client.get(f"/api/v1/movies/{movie.id}/images/poster?refresh=true")

        self.assertEqual(200, refresh.status_code)
        self.assertEqual(JPEG_BYTES, refresh.data)
        self.assertEqual("stale", refresh.headers.get("X-Cyber-Image-Cache"))
        first.close()
        refresh.close()

    def test_movie_image_endpoint_returns_404_when_source_missing(self):
        movie = self._movie(cover="")

        response = self.client.get(f"/api/v1/movies/{movie.id}/images/poster")
        payload = response.get_json()

        self.assertEqual(404, response.status_code)
        self.assertEqual(40480, payload["code"])

    @patch("backend.app.services.image_assets.requests.Session.get")
    def test_movie_image_endpoint_redirects_to_original_when_local_fetch_fails(self, mock_get):
        movie = self._movie()
        mock_get.side_effect = requests.RequestException("network down")

        response = self.client.get(f"/api/v1/movies/{movie.id}/images/poster")

        self.assertEqual(302, response.status_code)
        self.assertEqual("https://image.tmdb.org/t/p/w500/poster.jpg", response.headers.get("Location"))
        self.assertEqual("fallback_original", response.headers.get("X-Cyber-Image-Cache"))
        self.assertEqual("original", response.headers.get("X-Cyber-Image-Fallback"))
        self.assertEqual("50282", response.headers.get("X-Cyber-Image-Error-Code"))

    @patch("backend.app.services.image_assets.requests.Session.get")
    def test_movie_image_endpoint_redirects_to_original_when_source_returns_non_image_body(self, mock_get):
        movie = self._movie()
        mock_get.return_value = FakeImageResponse(body=b"<html>not an image</html>", content_type="image/jpeg")

        response = self.client.get(f"/api/v1/movies/{movie.id}/images/poster")

        self.assertEqual(302, response.status_code)
        self.assertEqual("https://image.tmdb.org/t/p/w500/poster.jpg", response.headers.get("Location"))
        self.assertEqual("fallback_original", response.headers.get("X-Cyber-Image-Cache"))
        self.assertEqual("50283", response.headers.get("X-Cyber-Image-Error-Code"))
