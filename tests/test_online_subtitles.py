from __future__ import annotations

import gzip
import io
import sys
import tempfile
import time
import types
import unittest
import zipfile
from pathlib import Path
from threading import Barrier, Event
from unittest.mock import call, patch
from urllib.parse import urlparse

import py7zr

from tests.path_cleaner_test_utils import PROJECT_ROOT

if str(PROJECT_ROOT) not in sys.path:
    sys.path.insert(0, str(PROJECT_ROOT))

from backend import config
from backend.app import create_app
from backend.app.extensions import db
from backend.app.models import MediaResource, Movie, ResourceSubtitle, StorageSource
from backend.app.services import online_subtitles
from backend.app.services.online_subtitle_providers import srtku_core, subhd_core
from backend.app.services.online_subtitles import OnlineSubtitleError, normalize_downloaded_subtitle_file


class FakeCDNResponse:
    def __init__(self, payload=None, status_code=200, text=""):
        self.payload = payload or {}
        self.status_code = status_code
        self.text = text
        self.content = b"{}"

    def json(self):
        return self.payload


class OnlineSubtitleRouteTests(unittest.TestCase):
    def setUp(self):
        self.cache_dir = tempfile.TemporaryDirectory()
        self.app = create_app({
            "TESTING": True,
            "SQLALCHEMY_DATABASE_URI": "sqlite:///:memory:",
            "CACHE_DIR": self.cache_dir.name,
        })
        self.ctx = self.app.app_context()
        self.ctx.push()
        db.drop_all()
        db.create_all()
        self.client = self.app.test_client()

        self.source = StorageSource(name="Local", type="local", config={"root_path": "/tmp"})
        db.session.add(self.source)
        db.session.commit()

    def tearDown(self):
        db.session.remove()
        db.drop_all()
        self.ctx.pop()
        self.cache_dir.cleanup()

    def _resource(self):
        movie = Movie(
            title="Online Subtitle Movie",
            original_title="Online Subtitle Movie",
            year=2026,
            cover="https://img.example/poster.jpg",
            scraper_source="TMDB",
        )
        db.session.add(movie)
        db.session.commit()

        resource = MediaResource(
            movie_id=movie.id,
            source_id=self.source.id,
            path="Movies/Online.Subtitle.Movie.2026.mkv",
            filename="Online.Subtitle.Movie.2026.mkv",
            size=1000,
        )
        db.session.add(resource)
        db.session.commit()
        return resource

    def _episode_resource(self):
        movie = Movie(
            title="Series Title",
            original_title="Series Title",
            year=2026,
            cover="https://img.example/poster.jpg",
            scraper_source="TMDB",
        )
        db.session.add(movie)
        db.session.commit()

        resource = MediaResource(
            movie_id=movie.id,
            source_id=self.source.id,
            path="Shows/Series Title/Season 02/Series.Title.S02E01.mkv",
            filename="Series.Title.S02E01.mkv",
            season=2,
            episode=1,
            size=1000,
        )
        db.session.add(resource)
        db.session.commit()
        return resource

    def _localized_movie_resource(self):
        movie = Movie(
            title="冰雪奇缘2",
            original_title="Frozen II",
            year=2019,
            cover="https://img.example/frozen2.jpg",
            scraper_source="TMDB",
        )
        db.session.add(movie)
        db.session.commit()

        resource = MediaResource(
            movie_id=movie.id,
            source_id=self.source.id,
            path="Movies/Frozen.II.2019.2160p.BluRay.REMUX.mkv",
            filename="Frozen.II.2019.2160p.BluRay.REMUX.mkv",
            size=1000,
        )
        db.session.add(resource)
        db.session.commit()
        return resource

    def _subtitle_zip(self):
        buffer = io.BytesIO()
        with zipfile.ZipFile(buffer, "w") as archive:
            archive.writestr("readme.txt", "not a subtitle")
            archive.writestr(
                "subs/feature.srt",
                "1\n00:00:00,000 --> 00:00:01,000\nSRT\n",
            )
            archive.writestr(
                "subs/feature.ass",
                "[Script Info]\nTitle: Feature\n[Events]\nDialogue: 0,0:00:00.00,0:00:01.00,Default,,0,0,0,,ASS\n",
            )
        return buffer.getvalue()

    def _nested_subtitle_zip(self):
        inner_buffer = io.BytesIO()
        with zipfile.ZipFile(inner_buffer, "w") as archive:
            archive.writestr(
                "nested/inner.srt",
                "1\n00:00:00,000 --> 00:00:01,000\nNested\n",
            )

        outer_buffer = io.BytesIO()
        with zipfile.ZipFile(outer_buffer, "w") as archive:
            archive.writestr("packed-subtitles.zip", inner_buffer.getvalue())
        return outer_buffer.getvalue()

    def _fake_skill_module(self, module_name):
        if module_name == "subhd_core":
            module = types.SimpleNamespace()
            module.make_session = lambda: object()
            module.search_subtitle = lambda query, session=None: [
                {
                    "hash": "abc123",
                    "film_name": "Online Subtitle Movie",
                    "title": "Online Subtitle Movie 简英双语",
                    "quality": "转载精修",
                    "download_number": "123",
                    "update_time": "2026-04-28",
                    "language": ["双语", "简体"],
                    "format": "ASS",
                    "file_size": "42KB",
                    "uploader": "tester",
                }
            ]

            def download_subtitle(source_key, session=None, max_retries=5, max_bytes=None):
                self.subhd_download_max_bytes = max_bytes
                if source_key == "zip123":
                    return {
                        "success": True,
                        "content": self._subtitle_zip(),
                        "ext": "zip",
                        "attempts": 1,
                    }
                if source_key == "nestedzip":
                    return {
                        "success": True,
                        "content": self._nested_subtitle_zip(),
                        "ext": "zip",
                        "attempts": 1,
                    }
                if source_key == "rar123":
                    return {
                        "success": True,
                        "content": b"Rar!\x1a\x07\x00unsupported",
                        "ext": "rar",
                        "attempts": 1,
                    }
                if source_key == "large":
                    return {
                        "success": True,
                        "content": b"1\n00:00:00,000 --> 00:00:01,000\nToo large\n",
                        "ext": "srt",
                        "attempts": 1,
                    }
                if source_key == "downloadlarge":
                    return {
                        "success": False,
                        "reason": "download_too_large",
                        "attempts": 1,
                    }
                if source_key == "explode":
                    raise RuntimeError("provider exploded")
                return {
                    "success": True,
                    "content": b"1\n00:00:00,000 --> 00:00:01,000\nHello\n",
                    "ext": "srt",
                    "attempts": 1,
                }

            module.download_subtitle = download_subtitle
            return module

        if module_name == "srtku_core":
            module = types.SimpleNamespace()
            module.BASE = "https://srtku.com"
            module.make_session = lambda: object()
            module.search_film = lambda query, page=1, session=None: {
                "titles": ["Online Subtitle Movie"],
                "list_urls": ["https://srtku.com/subs/online-subtitle-movie"],
            }
            module.search_subtitle = lambda list_url, session=None: [
                {
                    "title": "Online Subtitle Movie 特效字幕",
                    "quality": "5",
                    "download_number": "98",
                    "update_time": "2026-04-28",
                    "language": ["简体中文"],
                    "detail_url": "https://srtku.com/detail/srt987",
                }
            ]
            module.get_download_links = lambda detail_url, session=None: [
                {"provider": "server-a", "download_links": "https://srtku.example/a"},
                {"provider": "server-b", "download_links": "https://srtku.example/b"},
            ]

            def download_subtitle(
                download_url,
                outdir,
                session=None,
                auto_extract=True,
                remove_archive=True,
                max_bytes=None,
            ):
                self.srtku_download_kwargs = {
                    "auto_extract": auto_extract,
                    "remove_archive": remove_archive,
                    "max_bytes": max_bytes,
                }
                suffix = "b" if download_url.endswith("/b") else "a"
                if getattr(self, "srtku_archive_file", False):
                    path = Path(outdir) / f"online-subtitle-{suffix}.zip"
                    path.write_bytes(self._subtitle_zip())
                else:
                    path = Path(outdir) / f"online-subtitle-{suffix}.srt"
                    if getattr(self, "srtku_large_file", False):
                        path.write_bytes(b"x" * 1024)
                    else:
                        path.write_bytes(b"1\n00:00:00,000 --> 00:00:01,000\nSrtKu\n")
                return {
                    "ok": True,
                    "selected_subtitle": str(path),
                    "saved_path": str(path),
                    "bytes": path.stat().st_size,
                    "extracted": False,
                }

            module.download_subtitle = download_subtitle
            return module

        raise AssertionError(module_name)

    def test_online_provider_modules_are_loaded_from_backend_by_default(self):
        self.app.config["GET_SUBTITLES_SKILL_DIR"] = None

        subhd_path = online_subtitles._provider_script_path("subhd_core")
        srtku_path = online_subtitles._provider_script_path("srtku_core")

        self.assertIn("online_subtitle_providers", str(subhd_path))
        self.assertNotIn(".codex", str(subhd_path))
        self.assertTrue(subhd_path.is_file())
        self.assertTrue(srtku_path.is_file())
        self.assertEqual("https://subhd.tv", online_subtitles._load_skill_module("subhd_core").BASE)
        self.assertEqual("https://srtku.com", online_subtitles._load_skill_module("srtku_core").BASE)

    def test_online_provider_explicit_legacy_skill_override_is_still_supported(self):
        with tempfile.TemporaryDirectory() as skill_dir:
            scripts_dir = Path(skill_dir) / "scripts"
            scripts_dir.mkdir()
            (scripts_dir / "subhd_core.py").write_text("MARKER = 'override'\n", encoding="utf-8")
            self.app.config["GET_SUBTITLES_SKILL_DIR"] = skill_dir

            module = online_subtitles._load_skill_module("subhd_core")

        self.assertEqual("override", module.MARKER)

    def test_pc_backend_bundle_includes_online_providers_and_ocr_runtime(self):
        spec = (PROJECT_ROOT / "backend" / "cyber-backend.spec").read_text(encoding="utf-8")

        self.assertIn("online_subtitle_providers", spec)
        self.assertIn('collect_all("ddddocr")', spec)
        self.assertIn('collect_all("onnxruntime")', spec)
        self.assertIn('collect_all("PIL")', spec)
        self.assertIn('collect_all("numpy")', spec)
        self.assertIn('collect_all("cv2")', spec)
        self.assertNotIn('    "ddddocr",', spec)

    def test_online_provider_session_applies_configured_proxy(self):
        session = types.SimpleNamespace(proxies={}, trust_env=True)
        self.app.config["ONLINE_SUBTITLE_PROXIES"] = {
            "http": "http://127.0.0.1:7890",
            "https": "http://127.0.0.1:7890",
        }

        configured = online_subtitles._configure_provider_session(session)

        self.assertIs(configured, session)
        self.assertEqual("http://127.0.0.1:7890", session.proxies["http"])
        self.assertEqual("http://127.0.0.1:7890", session.proxies["https"])
        self.assertFalse(session.trust_env)

    def test_online_search_uses_subhd_and_srtku_but_ignores_opensubtitles(self):
        self.app.config["ONLINE_SUBTITLE_SUBHD_ENABLED"] = True
        resource = self._resource()

        with patch(
            "backend.app.services.online_subtitles._load_skill_module",
            side_effect=self._fake_skill_module,
        ):
            response = self.client.get(
                f"/api/v1/resources/{resource.id}/subtitles/online/search"
                "?providers=subhd,srtku,opensubtitles&query=Online%20Subtitle%20Movie"
            )

        self.assertEqual(200, response.status_code)
        data = response.get_json()["data"]
        self.assertEqual(["subhd", "srtku"], data["providers"]["used"])
        self.assertEqual("Online Subtitle Movie", data["providers"]["query_used"]["subhd"])
        self.assertEqual("Online Subtitle Movie", data["providers"]["query_used"]["srtku"])
        self.assertEqual(
            [{"id": "opensubtitles", "reason": "disabled_low_quality_source"}],
            data["providers"]["ignored"],
        )
        self.assertEqual(2, data["count"])
        self.assertEqual({"subhd": 1, "srtku": 1}, data["count_by_provider"])
        self.assertEqual("subhd:abc123", data["items"][0]["id"])
        self.assertEqual("subhd:abc123", data["items"][0]["candidate_id"])
        self.assertEqual("abc123", data["items"][0]["source_key"])
        self.assertEqual(0, data["items"][0]["downloads"][0]["download_index"])
        self.assertEqual("subhd:abc123", data["items"][0]["downloads"][0]["candidate_id"])
        self.assertEqual("srtku:srt987", data["items"][1]["id"])
        self.assertEqual("srtku:srt987", data["items"][1]["candidate_id"])
        self.assertEqual("srt987", data["items"][1]["source_key"])
        self.assertEqual(0, data["items"][1]["downloads"][0]["download_index"])

    def test_online_search_defaults_to_srtku_and_ignores_explicit_subhd(self):
        resource = self._resource()
        url = f"/api/v1/resources/{resource.id}/subtitles/online/search"
        ignored_subhd = {"id": "subhd", "reason": "temporarily_disabled_unstable"}
        for query, used, ignored in (
            ("", ["srtku"], []),
            ("?providers=subhd,srtku", ["srtku"], [ignored_subhd]),
            ("?providers=subhd", [], [ignored_subhd]),
        ):
            with self.subTest(query=query), patch.object(
                online_subtitles, "_load_skill_module", side_effect=self._fake_skill_module,
            ) as load_module:
                response = self.client.get(url + query)

                self.assertEqual(200, response.status_code)
                data = response.get_json()["data"]
                self.assertEqual(["srtku"], data["providers"]["enabled"])
                self.assertEqual(["srtku"], data["providers"]["default"])
                self.assertEqual(used, data["providers"]["used"])
                self.assertEqual(ignored, data["providers"]["ignored"])
                self.assertEqual([], data["providers"]["unsupported"])
                self.assertEqual([], data["providers"]["errors"])
                expected_candidates = ["srtku:srt987"] if used else []
                self.assertEqual(expected_candidates, [item["candidate_id"] for item in data["items"]])
                self.assertEqual([call("srtku_core")] if used else [], load_module.call_args_list)

    def test_online_search_subhd_opt_in_restores_both_default_providers(self):
        self.app.config["ONLINE_SUBTITLE_SUBHD_ENABLED"] = True
        resource = self._resource()

        with patch(
            "backend.app.services.online_subtitles._load_skill_module",
            side_effect=self._fake_skill_module,
        ) as load_module:
            response = self.client.get(
                f"/api/v1/resources/{resource.id}/subtitles/online/search"
                "?query=Online%20Subtitle%20Movie"
            )

        self.assertEqual(200, response.status_code)
        data = response.get_json()["data"]
        self.assertEqual(["subhd", "srtku"], data["providers"]["enabled"])
        self.assertEqual(["subhd", "srtku"], data["providers"]["default"])
        self.assertEqual(["subhd", "srtku"], data["providers"]["used"])
        self.assertEqual({"subhd": 1, "srtku": 1}, data["count_by_provider"])
        self.assertEqual({"subhd:abc123", "srtku:srt987"}, {item["candidate_id"] for item in data["items"]})
        self.assertCountEqual([call("subhd_core"), call("srtku_core")], load_module.call_args_list)

    def test_online_search_prefers_localized_title_before_original_title(self):
        self.app.config["ONLINE_SUBTITLE_SUBHD_ENABLED"] = True
        resource = self._localized_movie_resource()

        def fake_skill_module(module_name):
            module = types.SimpleNamespace()
            module.make_session = lambda: object()
            if module_name == "subhd_core":
                module.search_subtitle = lambda query, session=None: (
                    [
                        {
                            "hash": "frozen2-cn",
                            "film_name": "冰雪奇缘2",
                            "title": "Frozen.II.2019.2160p.BluRay.REMUX",
                            "download_number": "10",
                        }
                    ]
                    if query == "冰雪奇缘2"
                    else []
                )
                return module
            raise AssertionError(module_name)

        with patch(
            "backend.app.services.online_subtitles._load_skill_module",
            side_effect=fake_skill_module,
        ) as load_module:
            response = self.client.get(
                f"/api/v1/resources/{resource.id}/subtitles/online/search"
                "?providers=subhd"
            )

        self.assertEqual(200, response.status_code)
        data = response.get_json()["data"]
        self.assertEqual("冰雪奇缘2", data["query_candidates"][0])
        self.assertEqual("冰雪奇缘2", data["providers"]["query_used"]["subhd"])
        self.assertEqual("subhd:frozen2-cn", data["items"][0]["candidate_id"])
        self.assertEqual(["subhd"], data["providers"]["used"])
        load_module.assert_called_once_with("subhd_core")

    def test_online_search_reports_srtku_timeout_without_dropping_primary_results(self):
        self.app.config["ONLINE_SUBTITLE_SUBHD_ENABLED"] = True
        resource = self._resource()

        def fake_skill_module(module_name):
            module = types.SimpleNamespace()
            module.make_session = lambda: object()
            if module_name == "subhd_core":
                module.search_subtitle = lambda query, session=None: [
                    {"hash": "primary-1", "title": "Primary 1", "download_number": "3"},
                    {"hash": "primary-2", "title": "Primary 2", "download_number": "2"},
                    {"hash": "primary-3", "title": "Primary 3", "download_number": "1"},
                ]
                return module
            if module_name == "srtku_core":
                module.search_film = lambda query, page=1, session=None: (_ for _ in ()).throw(
                    TimeoutError("srtku timed out")
                )
                module.search_subtitle = lambda list_url, session=None: []
                return module
            raise AssertionError(f"unexpected fallback provider call: {module_name}")

        with patch(
            "backend.app.services.online_subtitles._load_skill_module",
            side_effect=fake_skill_module,
        ):
            response = self.client.get(
                f"/api/v1/resources/{resource.id}/subtitles/online/search"
                "?providers=subhd,srtku&limit=3"
            )

        self.assertEqual(200, response.status_code)
        data = response.get_json()["data"]
        self.assertEqual({"subhd": 3}, data["count_by_provider"])
        self.assertEqual([], data["providers"]["skipped"])
        self.assertIn("srtku", data["providers"]["query_attempts"])
        self.assertEqual("timeout", data["providers"]["errors"][0]["reason"])
        self.assertEqual("srtku", data["providers"]["errors"][0]["provider_id"])

    def test_online_search_reports_srtku_upstream_failures_and_keeps_subhd(self):
        self.app.config["ONLINE_SUBTITLE_SUBHD_ENABLED"] = True
        resource = self._resource()
        list_url = "https://srtku.com/subs/online-subtitle-movie"
        film_page = FakeCDNResponse(text=f'<div class="title"><p class="tt"><a href="{list_url}">Movie</a></p></div>')

        def load_module(name):
            return srtku_core if name == "srtku_core" else self._fake_skill_module(name)

        for failed_page, upstream, expected_message in (
            ("film", FakeCDNResponse(status_code=403), "HTTP 403"),
            ("list", FakeCDNResponse(status_code=503), "HTTP 503"),
            ("list", FakeCDNResponse(text="<html>security_verify_img</html>"), "verification failed"),
        ):
            with self.subTest(page=failed_page, expected_message=expected_message):
                def fetch(session, url):
                    if url == list_url or failed_page == "film":
                        return upstream
                    return film_page

                # Model the final response from the provider's existing fetch path.
                with patch.object(srtku_core, "_fetch", side_effect=fetch), patch.object(
                    online_subtitles, "_load_skill_module", side_effect=load_module
                ):
                    response = self.client.get(f"/api/v1/resources/{resource.id}/subtitles/online/search")

                self.assertEqual(200, response.status_code)
                data = response.get_json()["data"]
                self.assertEqual({"subhd": 1}, data["count_by_provider"])
                (error,) = data["providers"]["errors"]
                self.assertEqual("srtku", error["provider_id"])
                self.assertEqual(data["query"], error["query"])
                self.assertEqual("error", error["reason"])
                self.assertIn(expected_message, error["message"])

    def test_online_search_reports_subhd_upstream_failure_and_keeps_srtku(self):
        self.app.config["ONLINE_SUBTITLE_SUBHD_ENABLED"] = True
        resource = self._resource()

        def load_module(name):
            return subhd_core if name == "subhd_core" else self._fake_skill_module(name)

        with patch.object(subhd_core.requests.Session, "get", return_value=FakeCDNResponse(status_code=503)), patch.object(
            online_subtitles, "_load_skill_module", side_effect=load_module
        ):
            response = self.client.get(f"/api/v1/resources/{resource.id}/subtitles/online/search")

        self.assertEqual(200, response.status_code)
        data = response.get_json()["data"]
        self.assertEqual({"srtku": 1}, data["count_by_provider"])
        (error,) = data["providers"]["errors"]
        self.assertEqual("subhd", error["provider_id"])
        self.assertEqual("error", error["reason"])
        self.assertIn("HTTP 503", error["message"])

    def test_online_search_keeps_srtku_candidates_when_a_later_list_times_out(self):
        self.app.config["ONLINE_SUBTITLE_SUBHD_ENABLED"] = True
        resource = self._resource()
        release_list = Event()
        self.app.config["ONLINE_SUBTITLE_SRTKU_SEARCH_TIMEOUT_SECONDS"] = 0.6
        module = self._fake_skill_module("srtku_core")
        search_first_list = module.search_subtitle
        module.search_film = lambda *args, **kwargs: {
            "titles": ["First", "Second"], "list_urls": ["first", "second"],
        }

        def search_list(url, session=None):
            if url == "second":
                release_list.wait(4)
            return search_first_list(url, session=session)

        module.search_subtitle = search_list
        with patch.object(
            online_subtitles, "_load_skill_module",
            side_effect=lambda name: module if name == "srtku_core" else self._fake_skill_module(name),
        ):
            try:
                response = self.client.get(f"/api/v1/resources/{resource.id}/subtitles/online/search")
            finally:
                release_list.set()

        self.assertEqual(200, response.status_code)
        data = response.get_json()["data"]
        self.assertEqual({"subhd": 1, "srtku": 1}, data["count_by_provider"])
        self.assertEqual(data["query"], data["providers"]["query_used"]["srtku"])
        (error,) = data["providers"]["errors"]
        self.assertEqual("srtku", error["provider_id"])
        self.assertEqual("timeout", error["reason"])

    def test_online_search_runs_providers_in_parallel_with_app_config(self):
        self.app.config["ONLINE_SUBTITLE_SUBHD_ENABLED"] = True
        resource = self._resource()
        simultaneous = Barrier(2, timeout=2)
        proxies = {"https": "http://subtitle-proxy.example"}
        self.app.config["ONLINE_SUBTITLE_PROXIES"] = proxies

        def load_module(name):
            module = self._fake_skill_module(name)
            module.make_session = lambda: types.SimpleNamespace(proxies={}, trust_env=True)
            attr = "search_subtitle" if name == "subhd_core" else "search_film"
            search = getattr(module, attr)

            def synchronized_search(*args, session, **kwargs):
                simultaneous.wait()
                self.assertEqual(proxies, session.proxies)
                self.assertFalse(session.trust_env)
                return search(*args, session=session, **kwargs)

            setattr(module, attr, synchronized_search)
            return module

        with patch.object(online_subtitles, "_load_skill_module", side_effect=load_module):
            response = self.client.get(f"/api/v1/resources/{resource.id}/subtitles/online/search")

        self.assertEqual(200, response.status_code)
        data = response.get_json()["data"]
        self.assertEqual({"subhd": 1, "srtku": 1}, data["count_by_provider"])
        self.assertEqual([], data["providers"]["errors"])

    def test_online_search_16_second_response_budget_caps_all_keyword_attempts(self):
        self.app.config["ONLINE_SUBTITLE_SUBHD_ENABLED"] = True
        self.assertEqual(16.0, config.ONLINE_SUBTITLE_SEARCH_MAX_SECONDS)
        self.assertEqual(1.0, online_subtitles._SEARCH_RESPONSE_RESERVE_SECONDS)
        resource = self._episode_resource()
        release_stalled_calls = Event()
        first_keyword = "No Hit"
        self.app.config.update(
            ONLINE_SUBTITLE_SEARCH_TIMEOUT_SECONDS=60.0,
            ONLINE_SUBTITLE_SRTKU_SEARCH_TIMEOUT_SECONDS=60.0,
        )

        def search(query, **kwargs):
            if query != first_keyword:
                release_stalled_calls.wait(4)
            return []

        def load_module(name):
            if name == "subhd_core":
                return types.SimpleNamespace(make_session=object, search_subtitle=search)

            def search_film(query, **kwargs):
                search(query)
                return {"titles": [], "list_urls": []}

            return types.SimpleNamespace(make_session=object, search_film=search_film)

        # Scale the 16-second total and its 1-second reserve to keep the test fast.
        with patch.object(config, "ONLINE_SUBTITLE_SEARCH_MAX_SECONDS", 0.8), patch.object(
            online_subtitles, "_SEARCH_RESPONSE_RESERVE_SECONDS", 0.1
        ), patch.object(online_subtitles, "_load_skill_module", side_effect=load_module):
            start = time.monotonic()
            try:
                response = self.client.get(
                    f"/api/v1/resources/{resource.id}/subtitles/online/search?keyword=No%20Hit"
                )
                elapsed = time.monotonic() - start
            finally:
                release_stalled_calls.set()

        self.assertLess(elapsed, 1.6)
        self.assertEqual(200, response.status_code)
        data = response.get_json()["data"]
        self.assertEqual([], data["items"])
        self.assertEqual(
            {"subhd": [first_keyword, "Series Title"], "srtku": [first_keyword, "Series Title"]},
            data["providers"]["query_attempts"],
        )
        self.assertEqual(
            [("subhd", "Series Title", "timeout"), ("srtku", "Series Title", "timeout")],
            [(error["provider_id"], error["query"], error["reason"]) for error in data["providers"]["errors"]],
        )

    def test_online_search_falls_back_to_resource_title_when_override_has_no_hits(self):
        self.app.config["ONLINE_SUBTITLE_SUBHD_ENABLED"] = True
        resource = self._resource()

        def fake_skill_module(module_name):
            module = self._fake_skill_module(module_name)
            if module_name == "subhd_core":
                original_search = module.search_subtitle
                module.search_subtitle = lambda query, session=None: (
                    [] if query == "No Match" else original_search(query, session=session)
                )
            if module_name == "srtku_core":
                original_search_film = module.search_film
                module.search_film = lambda query, page=1, session=None: (
                    {"titles": [], "list_urls": []}
                    if query == "No Match"
                    else original_search_film(query, page=page, session=session)
                )
            return module

        with patch(
            "backend.app.services.online_subtitles._load_skill_module",
            side_effect=fake_skill_module,
        ):
            response = self.client.get(
                f"/api/v1/resources/{resource.id}/subtitles/online/search"
                "?providers=subhd,srtku&query=No%20Match"
            )

        self.assertEqual(200, response.status_code)
        data = response.get_json()["data"]
        self.assertEqual("No Match", data["query"])
        self.assertIn("Online Subtitle Movie", data["query_candidates"])
        self.assertEqual("Online Subtitle Movie", data["providers"]["query_used"]["subhd"])
        self.assertEqual("Online Subtitle Movie", data["providers"]["query_used"]["srtku"])
        self.assertEqual(2, data["count"])

    def test_online_search_accepts_keyword_alias_before_query(self):
        self.app.config["ONLINE_SUBTITLE_SUBHD_ENABLED"] = True
        resource = self._resource()

        def fake_skill_module(module_name):
            module = self._fake_skill_module(module_name)
            if module_name == "subhd_core":
                original_search = module.search_subtitle
                module.search_subtitle = lambda query, session=None: (
                    original_search(query, session=session) if query == "Manual Keyword" else []
                )
            if module_name == "srtku_core":
                original_search_film = module.search_film
                module.search_film = lambda query, page=1, session=None: (
                    original_search_film(query, page=page, session=session)
                    if query == "Manual Keyword"
                    else {"titles": [], "list_urls": []}
                )
            return module

        with patch(
            "backend.app.services.online_subtitles._load_skill_module",
            side_effect=fake_skill_module,
        ):
            response = self.client.get(
                f"/api/v1/resources/{resource.id}/subtitles/online/search"
                "?providers=subhd,srtku&query=No%20Match&keyword=Manual%20Keyword"
            )

        self.assertEqual(200, response.status_code)
        data = response.get_json()["data"]
        self.assertEqual("Manual Keyword", data["query"])
        self.assertEqual(["Manual Keyword", "No Match"], data["query_candidates"][:2])
        self.assertEqual("Manual Keyword", data["providers"]["query_used"]["subhd"])
        self.assertEqual("Manual Keyword", data["providers"]["query_used"]["srtku"])
        self.assertEqual(2, data["count"])

    def test_online_search_prioritizes_matching_episode_candidates(self):
        self.app.config["ONLINE_SUBTITLE_SUBHD_ENABLED"] = True
        resource = self._episode_resource()

        def fake_skill_module(module_name):
            module = types.SimpleNamespace()
            module.make_session = lambda: object()
            if module_name == "subhd_core":
                def search_subtitle(query, session=None):
                    if query == "Series Title":
                        return [
                            {
                                "hash": "wrong-season",
                                "film_name": "Series Title Season 1",
                                "title": "Series.Title.S01E08.High.Downloads",
                                "download_number": "9999",
                            }
                        ]
                    if query == "Series Title S02E01":
                        return [
                            {
                                "hash": "right-episode",
                                "film_name": "Series Title Season 2",
                                "title": "Series.Title.S02E01.Low.Downloads",
                                "download_number": "1",
                            }
                        ]
                    return []

                module.search_subtitle = search_subtitle
                return module
            if module_name == "srtku_core":
                module.BASE = "https://srtku.com"
                module.search_film = lambda query, page=1, session=None: {"titles": [], "list_urls": []}
                module.search_subtitle = lambda list_url, session=None: []
                return module
            raise AssertionError(module_name)

        with patch(
            "backend.app.services.online_subtitles._load_skill_module",
            side_effect=fake_skill_module,
        ):
            response = self.client.get(
                f"/api/v1/resources/{resource.id}/subtitles/online/search"
                "?providers=subhd&keyword=Series%20Title&max_query_attempts=6"
            )

        self.assertEqual(200, response.status_code)
        data = response.get_json()["data"]
        self.assertEqual("subhd:right-episode", data["items"][0]["id"])
        self.assertEqual("subhd:wrong-season", data["items"][1]["id"])
        self.assertEqual(["Series Title", "Series Title 2026", "Series Title S02E01"], data["providers"]["query_attempts"]["subhd"][:3])

    def test_online_search_accepts_multiple_keywords(self):
        self.app.config["ONLINE_SUBTITLE_SUBHD_ENABLED"] = True
        resource = self._resource()

        def fake_skill_module(module_name):
            module = self._fake_skill_module(module_name)
            if module_name == "subhd_core":
                original_search = module.search_subtitle
                module.search_subtitle = lambda query, session=None: (
                    original_search(query, session=session) if query == "Manual Keyword" else []
                )
            if module_name == "srtku_core":
                original_search_film = module.search_film
                module.search_film = lambda query, page=1, session=None: (
                    original_search_film(query, page=page, session=session)
                    if query == "Manual Keyword"
                    else {"titles": [], "list_urls": []}
                )
            return module

        with patch(
            "backend.app.services.online_subtitles._load_skill_module",
            side_effect=fake_skill_module,
        ):
            response = self.client.get(
                f"/api/v1/resources/{resource.id}/subtitles/online/search"
                "?providers=subhd,srtku&keywords=Bad%20Name%EF%BC%8CManual%20Keyword"
            )

        self.assertEqual(200, response.status_code)
        data = response.get_json()["data"]
        self.assertEqual(["Bad Name", "Manual Keyword"], data["query_candidates"][:2])
        self.assertEqual("Manual Keyword", data["providers"]["query_used"]["subhd"])
        self.assertEqual("Manual Keyword", data["providers"]["query_used"]["srtku"])
        self.assertEqual(2, data["count"])

    def test_online_search_adds_tv_season_episode_query_candidates(self):
        self.app.config["ONLINE_SUBTITLE_SUBHD_ENABLED"] = True
        resource = self._episode_resource()

        with patch(
            "backend.app.services.online_subtitles._load_skill_module",
            side_effect=self._fake_skill_module,
        ):
            response = self.client.get(
                f"/api/v1/resources/{resource.id}/subtitles/online/search"
                "?providers=subhd,srtku&keyword=Series%20Title2"
            )

        self.assertEqual(200, response.status_code)
        query_candidates = response.get_json()["data"]["query_candidates"]
        self.assertIn("Series Title 第2季", query_candidates)
        self.assertIn("Series Title 第二季", query_candidates)
        self.assertIn("Series Title S02E01", query_candidates)
        self.assertIn("Series Title 第二季 第一集", query_candidates)

    def test_online_search_does_not_report_query_used_when_no_provider_hits(self):
        self.app.config["ONLINE_SUBTITLE_SUBHD_ENABLED"] = True
        resource = self._episode_resource()

        def fake_empty_skill_module(module_name):
            module = types.SimpleNamespace()
            module.make_session = lambda: object()
            if module_name == "subhd_core":
                module.search_subtitle = lambda query, session=None: []
                return module
            if module_name == "srtku_core":
                module.search_film = lambda query, page=1, session=None: {"titles": [], "list_urls": []}
                module.search_subtitle = lambda list_url, session=None: []
                return module
            raise AssertionError(module_name)

        with patch(
            "backend.app.services.online_subtitles._load_skill_module",
            side_effect=fake_empty_skill_module,
        ):
            response = self.client.get(
                f"/api/v1/resources/{resource.id}/subtitles/online/search"
                "?providers=subhd,srtku&keyword=No%20Hit"
            )

        self.assertEqual(200, response.status_code)
        data = response.get_json()["data"]
        self.assertEqual(0, data["count"])
        self.assertEqual([], data["providers"]["errors"])
        self.assertEqual({}, data["providers"]["query_used"])
        self.assertIn("No Hit", data["providers"]["query_attempts"]["subhd"])
        self.assertIn("Series Title S02E01", data["providers"]["query_attempts"]["srtku"])

    def test_online_search_prioritizes_web_text_subtitles_over_bitmap_subtitles(self):
        self.app.config["ONLINE_SUBTITLE_SUBHD_ENABLED"] = True
        resource = self._resource()

        def fake_skill_module(module_name):
            module = types.SimpleNamespace()
            module.make_session = lambda: object()
            if module_name == "subhd_core":
                module.search_subtitle = lambda query, session=None: [
                    {
                        "hash": "sup-high",
                        "film_name": "Online Subtitle Movie",
                        "title": "Online Subtitle Movie UHD PGS",
                        "format": "SUP",
                        "download_number": "9999",
                    },
                    {
                        "hash": "ass-low",
                        "film_name": "Online Subtitle Movie",
                        "title": "Online Subtitle Movie Web ASS",
                        "format": "ASS",
                        "download_number": "1",
                    },
                ]
                return module
            if module_name == "srtku_core":
                module.BASE = "https://srtku.com"
                module.search_film = lambda query, page=1, session=None: {"titles": [], "list_urls": []}
                module.search_subtitle = lambda list_url, session=None: []
                return module
            raise AssertionError(module_name)

        with patch(
            "backend.app.services.online_subtitles._load_skill_module",
            side_effect=fake_skill_module,
        ):
            response = self.client.get(
                f"/api/v1/resources/{resource.id}/subtitles/online/search"
                "?providers=subhd&keyword=Online%20Subtitle%20Movie"
            )

        self.assertEqual(200, response.status_code)
        items = response.get_json()["data"]["items"]
        self.assertEqual("subhd:ass-low", items[0]["candidate_id"])
        self.assertEqual("ass", items[0]["format_normalized"])
        self.assertTrue(items[0]["web_player"]["supported"])
        self.assertTrue(items[0]["web_player"]["requires_conversion"])
        self.assertEqual("subhd:sup-high", items[1]["candidate_id"])
        self.assertEqual("sup", items[1]["format_normalized"])
        self.assertFalse(items[1]["web_player"]["supported"])
        self.assertEqual("bitmap_subtitle_not_supported", items[1]["web_player"]["reason"])

    def test_online_download_returns_subhd_file_stream(self):
        self.app.config["ONLINE_SUBTITLE_SUBHD_ENABLED"] = True
        resource = self._resource()

        with patch(
            "backend.app.services.online_subtitles._load_skill_module",
            side_effect=self._fake_skill_module,
        ):
            response = self.client.post(
                f"/api/v1/resources/{resource.id}/subtitles/online/download",
                json={"candidate_id": "subhd:abc123"},
            )

        self.assertEqual(200, response.status_code)
        self.assertEqual("application/x-subrip; charset=utf-8", response.headers["Content-Type"])
        self.assertEqual("subhd", response.headers["X-Cyber-Subtitle-Provider"])
        self.assertEqual("false", response.headers["X-Cyber-Subtitle-Extracted"])
        self.assertIn("filename*=UTF-8''", response.headers["Content-Disposition"])
        self.assertIn(b"Hello", response.data)

    def test_online_download_extracts_zip_and_returns_real_subtitle_file(self):
        self.app.config["ONLINE_SUBTITLE_SUBHD_ENABLED"] = True
        resource = self._resource()

        with patch(
            "backend.app.services.online_subtitles._load_skill_module",
            side_effect=self._fake_skill_module,
        ):
            response = self.client.post(
                f"/api/v1/resources/{resource.id}/subtitles/online/download",
                json={"candidate_id": "subhd:zip123"},
            )

        self.assertEqual(200, response.status_code)
        self.assertEqual("text/plain; charset=utf-8", response.headers["Content-Type"])
        self.assertEqual("true", response.headers["X-Cyber-Subtitle-Extracted"])
        self.assertEqual("zip", response.headers["X-Cyber-Subtitle-Archive-Kind"])
        self.assertIn("feature.ass", response.headers["Content-Disposition"])
        self.assertIn(b"Dialogue:", response.data)

    def test_online_download_extracts_nested_zip(self):
        self.app.config["ONLINE_SUBTITLE_SUBHD_ENABLED"] = True
        resource = self._resource()

        with patch(
            "backend.app.services.online_subtitles._load_skill_module",
            side_effect=self._fake_skill_module,
        ):
            response = self.client.post(
                f"/api/v1/resources/{resource.id}/subtitles/online/download",
                json={"candidate_id": "subhd:nestedzip"},
            )

        self.assertEqual(200, response.status_code)
        self.assertEqual("application/x-subrip; charset=utf-8", response.headers["Content-Type"])
        self.assertEqual("true", response.headers["X-Cyber-Subtitle-Extracted"])
        self.assertEqual("zip", response.headers["X-Cyber-Subtitle-Archive-Kind"])
        self.assertIn("inner.srt", response.headers["Content-Disposition"])
        self.assertIn(b"Nested", response.data)

    def test_online_download_returns_unsupported_media_for_rar_archive(self):
        self.app.config["ONLINE_SUBTITLE_SUBHD_ENABLED"] = True
        resource = self._resource()

        with patch(
            "backend.app.services.online_subtitles._load_skill_module",
            side_effect=self._fake_skill_module,
        ):
            response = self.client.post(
                f"/api/v1/resources/{resource.id}/subtitles/online/download",
                json={"candidate_id": "subhd:rar123"},
            )

        self.assertEqual(415, response.status_code)
        self.assertEqual(41566, response.get_json()["code"])

    def test_online_download_returns_payload_too_large_for_oversized_subtitle(self):
        self.app.config["ONLINE_SUBTITLE_SUBHD_ENABLED"] = True
        resource = self._resource()

        self.app.config["ONLINE_SUBTITLE_EXTRACTED_MAX_BYTES"] = 8
        with patch(
            "backend.app.services.online_subtitles._load_skill_module",
            side_effect=self._fake_skill_module,
        ):
            response = self.client.post(
                f"/api/v1/resources/{resource.id}/subtitles/online/download",
                json={"candidate_id": "subhd:large"},
            )

        self.assertEqual(413, response.status_code)
        self.assertEqual(41369, response.get_json()["code"])
        self.assertIn("too large", response.get_json()["msg"])

    def test_online_download_returns_payload_too_large_for_provider_download_limit(self):
        self.app.config["ONLINE_SUBTITLE_SUBHD_ENABLED"] = True
        resource = self._resource()

        with patch(
            "backend.app.services.online_subtitles._load_skill_module",
            side_effect=self._fake_skill_module,
        ):
            response = self.client.post(
                f"/api/v1/resources/{resource.id}/subtitles/online/download",
                json={"candidate_id": "subhd:downloadlarge"},
            )

        self.assertEqual(413, response.status_code)
        self.assertEqual(41369, response.get_json()["code"])

    def test_srtku_download_uses_backend_archive_extraction(self):
        resource = self._resource()
        self.srtku_archive_file = True

        with patch(
            "backend.app.services.online_subtitles._load_skill_module",
            side_effect=self._fake_skill_module,
        ):
            result = online_subtitles.download_online_subtitle(resource, "srtku:srt987")

        self.assertEqual("feature.ass", result["filename"])
        self.assertTrue(result["meta"]["extracted"])
        self.assertEqual("zip", result["meta"]["archive_kind"])
        self.assertFalse(self.srtku_download_kwargs["auto_extract"])
        self.assertFalse(self.srtku_download_kwargs["remove_archive"])
        self.assertEqual(20 * 1024 * 1024, self.srtku_download_kwargs["max_bytes"])

    def test_srtku_download_legacy_provider_output_is_size_checked(self):
        resource = self._resource()
        self.srtku_large_file = True
        self.app.config["ONLINE_SUBTITLE_DOWNLOAD_MAX_BYTES"] = 8

        with patch(
            "backend.app.services.online_subtitles._load_skill_module",
            side_effect=self._fake_skill_module,
        ):
            response = self.client.post(
                f"/api/v1/resources/{resource.id}/subtitles/online/download",
                json={"candidate_id": "srtku:srt987"},
            )

        self.assertEqual(413, response.status_code)
        self.assertEqual(41369, response.get_json()["code"])

    def test_online_download_provider_exception_returns_diagnostic_bad_gateway(self):
        self.app.config["ONLINE_SUBTITLE_SUBHD_ENABLED"] = True
        resource = self._resource()

        with patch(
            "backend.app.services.online_subtitles._load_skill_module",
            side_effect=self._fake_skill_module,
        ):
            response = self.client.post(
                f"/api/v1/resources/{resource.id}/subtitles/online/download",
                json={"candidate_id": "subhd:explode"},
            )

        self.assertEqual(502, response.status_code)
        payload = response.get_json()
        self.assertEqual(50260, payload["code"])
        self.assertIn("SubHD download failed: RuntimeError", payload["msg"])

    def test_online_subtitle_normalization_enforces_default_size_limit(self):
        resource = self._resource()
        content = b"1\n00:00:00,000 --> 00:00:01,000\n" + b"x" * (20 * 1024 * 1024 + 1)

        with self.assertRaises(OnlineSubtitleError) as context:
            normalize_downloaded_subtitle_file(
                resource,
                "subhd",
                "large-default",
                "large-default.srt",
                content,
            )

        self.assertEqual(413, context.exception.http_status)
        self.assertEqual(41369, context.exception.code)

    def test_online_subtitle_size_limit_can_be_explicitly_disabled(self):
        resource = self._resource()
        self.app.config["ONLINE_SUBTITLE_EXTRACTED_MAX_BYTES"] = 0
        content = b"1\n00:00:00,000 --> 00:00:01,000\n" + b"x" * (20 * 1024 * 1024 + 1)

        result = normalize_downloaded_subtitle_file(
            resource,
            "subhd",
            "large-disabled",
            "large-disabled.srt",
            content,
        )

        self.assertEqual(len(content), len(result["content"]))

    def test_online_subtitle_zip_member_limit_is_enforced_during_read(self):
        resource = self._resource()
        self.app.config["ONLINE_SUBTITLE_EXTRACTED_MAX_BYTES"] = 8
        buffer = io.BytesIO()
        with zipfile.ZipFile(buffer, "w", compression=zipfile.ZIP_DEFLATED) as archive:
            archive.writestr("large.srt", b"x" * 1024)

        with self.assertRaises(OnlineSubtitleError) as context:
            normalize_downloaded_subtitle_file(
                resource,
                "subhd",
                "large-zip",
                "large.zip",
                buffer.getvalue(),
            )

        self.assertEqual(413, context.exception.http_status)
        self.assertEqual(41369, context.exception.code)

    def test_online_subtitle_archive_entry_limit_is_enforced(self):
        resource = self._resource()
        self.app.config["ONLINE_SUBTITLE_ARCHIVE_MAX_ENTRIES"] = 1
        buffer = io.BytesIO()
        with zipfile.ZipFile(buffer, "w") as archive:
            archive.writestr("first.srt", b"first")
            archive.writestr("second.srt", b"second")

        with self.assertRaises(OnlineSubtitleError) as context:
            normalize_downloaded_subtitle_file(
                resource,
                "subhd",
                "many-entries",
                "many.zip",
                buffer.getvalue(),
            )

        self.assertEqual(413, context.exception.http_status)
        self.assertEqual(41369, context.exception.code)

    def test_online_subtitle_archive_total_limit_is_enforced(self):
        resource = self._resource()
        self.app.config["ONLINE_SUBTITLE_EXTRACTED_MAX_BYTES"] = 1024
        self.app.config["ONLINE_SUBTITLE_ARCHIVE_TOTAL_MAX_BYTES"] = 12
        buffer = io.BytesIO()
        with zipfile.ZipFile(buffer, "w") as archive:
            archive.writestr("first.srt", b"12345678")
            archive.writestr("second.srt", b"abcdefgh")

        with self.assertRaises(OnlineSubtitleError) as context:
            normalize_downloaded_subtitle_file(
                resource,
                "subhd",
                "large-total",
                "large-total.zip",
                buffer.getvalue(),
            )

        self.assertEqual(413, context.exception.http_status)
        self.assertEqual(41369, context.exception.code)

    def test_online_subtitle_gzip_limit_is_enforced_during_read(self):
        resource = self._resource()
        self.app.config["ONLINE_SUBTITLE_EXTRACTED_MAX_BYTES"] = 8

        with self.assertRaises(OnlineSubtitleError) as context:
            normalize_downloaded_subtitle_file(
                resource,
                "subhd",
                "large-gzip",
                "large.srt.gz",
                gzip.compress(b"x" * 1024),
            )

        self.assertEqual(413, context.exception.http_status)
        self.assertEqual(41369, context.exception.code)

    def test_online_subtitle_7z_member_limit_is_preflighted(self):
        resource = self._resource()
        self.app.config["ONLINE_SUBTITLE_EXTRACTED_MAX_BYTES"] = 8
        buffer = io.BytesIO()
        with py7zr.SevenZipFile(buffer, "w") as archive:
            archive.writestr(b"x" * 1024, "large.srt")

        with self.assertRaises(OnlineSubtitleError) as context:
            normalize_downloaded_subtitle_file(
                resource,
                "subhd",
                "large-7z",
                "large.7z",
                buffer.getvalue(),
            )

        self.assertEqual(413, context.exception.http_status)
        self.assertEqual(41369, context.exception.code)

    def test_online_subtitle_7z_archive_extracts_subtitle(self):
        resource = self._resource()
        buffer = io.BytesIO()
        with tempfile.TemporaryDirectory() as tmpdir:
            subtitle_path = Path(tmpdir) / "feature.srt"
            subtitle_path.write_bytes(b"1\n00:00:00,000 --> 00:00:01,000\nSeven\n")
            subtitle_path.chmod(0o600)
            # Archive a real file so py7zr records its owner-readable permissions.
            with py7zr.SevenZipFile(buffer, "w") as archive:
                archive.write(subtitle_path, arcname=subtitle_path.name)

        result = normalize_downloaded_subtitle_file(
            resource,
            "subhd",
            "feature-7z",
            "feature.7z",
            buffer.getvalue(),
        )

        self.assertEqual("feature.srt", result["filename"])
        self.assertEqual("7z", result["meta"]["archive_kind"])
        self.assertIn(b"Seven", result["content"])

    def test_online_download_accepts_string_srtku_download_index(self):
        resource = self._resource()

        with patch(
            "backend.app.services.online_subtitles._load_skill_module",
            side_effect=self._fake_skill_module,
        ):
            response = self.client.post(
                f"/api/v1/resources/{resource.id}/subtitles/online/download",
                json={"candidate_id": "srtku:srt987", "download_index": "1"},
            )

        self.assertEqual(200, response.status_code)
        self.assertEqual("application/x-subrip; charset=utf-8", response.headers["Content-Type"])
        self.assertEqual("srtku", response.headers["X-Cyber-Subtitle-Provider"])
        self.assertIn("online-subtitle-b.srt", response.headers["Content-Disposition"])
        self.assertIn(b"SrtKu", response.data)

    def test_online_download_rejects_ignored_opensubtitles_provider(self):
        resource = self._resource()

        response = self.client.post(
            f"/api/v1/resources/{resource.id}/subtitles/online/download",
            json={"candidate_id": "opensubtitles:123"},
        )

        self.assertEqual(400, response.status_code)
        self.assertEqual(40062, response.get_json()["code"])

    def test_online_download_and_bind_reject_disabled_subhd_candidate(self):
        resource = self._resource()
        with patch.object(online_subtitles, "_load_skill_module") as load_module:
            for action, payload in (
                ("download", {"candidate_id": "subhd:abc123"}),
                ("bind", {"candidate_id": "subhd:abc123", "confirm": True}),
            ):
                with self.subTest(action=action):
                    response = self.client.post(
                        f"/api/v1/resources/{resource.id}/subtitles/online/{action}", json=payload,
                    )
                    self.assertEqual(400, response.status_code)
                    self.assertEqual(40062, response.get_json()["code"])
                    self.assertEqual("SubHD subtitle provider is temporarily disabled", response.get_json()["msg"])

        load_module.assert_not_called()
        self.assertIsNone(ResourceSubtitle.query.filter_by(resource_id=resource.id).first())

    def test_online_bind_requires_manual_confirmation(self):
        self.app.config["ONLINE_SUBTITLE_SUBHD_ENABLED"] = True
        resource = self._resource()

        response = self.client.post(
            f"/api/v1/resources/{resource.id}/subtitles/online/bind",
            json={"candidate_id": "subhd:abc123"},
        )

        self.assertEqual(400, response.status_code)
        self.assertEqual(40064, response.get_json()["code"])

    def test_online_bind_saves_confirmed_subtitle_and_exposes_stream_url(self):
        self.app.config["ONLINE_SUBTITLE_SUBHD_ENABLED"] = True
        resource = self._resource()

        with patch(
            "backend.app.services.online_subtitles._load_skill_module",
            side_effect=self._fake_skill_module,
        ):
            response = self.client.post(
                f"/api/v1/resources/{resource.id}/subtitles/online/bind",
                json={"candidate_id": "subhd:abc123", "confirm": True},
            )

        self.assertEqual(200, response.status_code)
        data = response.get_json()["data"]
        subtitle = data["subtitle"]
        self.assertEqual("online_bound", subtitle["source"])
        self.assertEqual("manual_confirmed_online", subtitle["match"])
        self.assertEqual("subhd:abc123", subtitle["online"]["candidate_id"])
        self.assertTrue(subtitle["online"]["confirmed"])
        self.assertEqual("Online Subtitle Movie 简英双语", subtitle["display_name"])
        self.assertEqual(
            {
                "code": "zh-Hans",
                "label": "Chinese Simplified + English",
                "source": "online_candidate",
            },
            subtitle["language"],
        )
        self.assertEqual("Chinese Simplified + English SRT (SubHD)", subtitle["label"])
        self.assertEqual(["双语", "简体"], subtitle["online"]["meta"]["candidate"]["language"])
        self.assertEqual("Online Subtitle Movie 简英双语", subtitle["online"]["meta"]["candidate"]["title"])
        self.assertEqual(subtitle["id"], data["playback"]["subtitles"]["default_subtitle_id"])
        self.assertTrue(subtitle["web_player"]["supported"])
        self.assertTrue(subtitle["web_player"]["requires_conversion"])
        self.assertEqual("vtt", subtitle["web_player"]["format"])
        row = db.session.get(ResourceSubtitle, subtitle["id"])
        self.assertEqual(subtitle["language"], row.language)

        subtitle_url = subtitle["url"]
        stream_path = urlparse(subtitle_url).path + "?" + urlparse(subtitle_url).query
        stream_response = self.client.get(stream_path)

        self.assertEqual(200, stream_response.status_code)
        self.assertIn("application/x-subrip", stream_response.headers["Content-Type"])
        self.assertIn(b"Hello", stream_response.data)
        stream_response.close()

        web_url = subtitle["web_player"]["url"]
        web_path = urlparse(web_url).path + "?" + urlparse(web_url).query
        web_response = self.client.get(web_path)

        self.assertEqual(200, web_response.status_code)
        self.assertEqual("text/vtt; charset=utf-8", web_response.headers["Content-Type"])
        self.assertTrue(web_response.get_data(as_text=True).startswith("WEBVTT"))
        self.assertIn("00:00:00.000 --> 00:00:01.000", web_response.get_data(as_text=True))
        web_response.close()

    def test_online_bind_rejects_duplicate_candidate_without_user_reselection(self):
        self.app.config["ONLINE_SUBTITLE_SUBHD_ENABLED"] = True
        resource = self._resource()

        with patch(
            "backend.app.services.online_subtitles._load_skill_module",
            side_effect=self._fake_skill_module,
        ):
            first = self.client.post(
                f"/api/v1/resources/{resource.id}/subtitles/online/bind",
                json={"candidate_id": "subhd:abc123", "confirm": True},
            )
            second = self.client.post(
                f"/api/v1/resources/{resource.id}/subtitles/online/bind",
                json={"candidate_id": "subhd:abc123", "confirm": True},
            )

        self.assertEqual(200, first.status_code)
        self.assertEqual(409, second.status_code)
        self.assertEqual(40960, second.get_json()["code"])

    def test_manual_upload_subtitle_saves_to_cache_and_exposes_stream_url(self):
        resource = self._resource()

        response = self.client.post(
            f"/api/v1/resources/{resource.id}/subtitles/upload",
            data={
                "file": (
                    io.BytesIO(b"1\n00:00:00,000 --> 00:00:01,000\nManual\n"),
                    "Manual.zh-Hans.srt",
                ),
                "set_default": "true",
            },
            content_type="multipart/form-data",
        )

        self.assertEqual(200, response.status_code)
        data = response.get_json()["data"]
        subtitle = data["subtitle"]
        self.assertTrue(data["uploaded"])
        self.assertEqual("manual_upload", subtitle["source"])
        self.assertEqual("manual_uploaded", subtitle["match"])
        self.assertEqual("srt", subtitle["format"])
        self.assertTrue(subtitle["is_default"])
        self.assertEqual(subtitle["id"], data["subtitles"]["default_subtitle_id"])
        self.assertTrue(subtitle["upload"]["confirmed"])
        self.assertTrue(subtitle["web_player"]["supported"])
        self.assertTrue(subtitle["web_player"]["requires_conversion"])

        row = db.session.get(ResourceSubtitle, subtitle["id"])
        self.assertIsNotNone(row)
        self.assertEqual("manual_upload", row.source)
        self.assertTrue((Path(self.cache_dir.name) / row.storage_path).exists())

        subtitle_url = subtitle["url"]
        stream_path = urlparse(subtitle_url).path + "?" + urlparse(subtitle_url).query
        stream_response = self.client.get(stream_path)

        self.assertEqual(200, stream_response.status_code)
        self.assertIn("application/x-subrip", stream_response.headers["Content-Type"])
        self.assertIn(b"Manual", stream_response.data)
        stream_response.close()

    @patch("backend.app.services.cdn_assets.requests.request")
    @patch("backend.app.services.cdn_assets.requests.get")
    def test_manual_upload_subtitle_uploads_original_and_webvtt_to_supercdn_china_all_bucket(
        self,
        mock_cdn_get,
        mock_cdn_request,
    ):
        resource = self._resource()
        self.app.config.update({
            "CDN_PROVIDER": "supercdn",
            "SUPERCDN_ENABLED": True,
            "SUPERCDN_URL": "https://qwk.ccwu.cc",
            "SUPERCDN_TOKEN": "root-token",
            "SUPERCDN_BUCKET": "cyberstream-cn-assets",
            "SUPERCDN_ROUTE_PROFILE": "china_all",
        })
        mock_cdn_get.side_effect = [
            FakeCDNResponse(status_code=404, text="not found"),
            FakeCDNResponse({"slug": "cyberstream-cn-assets", "route_profile": "china_all"}, status_code=200),
        ]

        uploaded_paths = []

        def cdn_request(method, url, **kwargs):
            if url.endswith("/api/v1/asset-buckets"):
                self.assertEqual("china_all", kwargs["json"]["route_profile"])
                self.assertEqual("cyberstream-cn-assets", kwargs["json"]["slug"])
                self.assertEqual(["image", "document"], kwargs["json"]["allowed_types"])
                return FakeCDNResponse({"slug": "cyberstream-cn-assets"}, status_code=201)

            self.assertIn("/api/v1/asset-buckets/cyberstream-cn-assets/objects", url)
            logical_path = kwargs["data"]["path"]
            uploaded_paths.append(logical_path)
            self.assertEqual("document", kwargs["data"]["asset_type"])
            return FakeCDNResponse({
                "bucket": "cyberstream-cn-assets",
                "url": f"/a/cyberstream-cn-assets/{logical_path}",
                "public_url": f"https://qwk.ccwu.cc/a/cyberstream-cn-assets/{logical_path}",
                "urls": [f"https://qwk.ccwu.cc/a/cyberstream-cn-assets/{logical_path}"],
            }, status_code=201)

        mock_cdn_request.side_effect = cdn_request

        response = self.client.post(
            f"/api/v1/resources/{resource.id}/subtitles/upload",
            data={
                "file": (
                    io.BytesIO(b"1\n00:00:00,000 --> 00:00:01,000\nManual\n"),
                    "Manual.zh-Hans.srt",
                ),
            },
            content_type="multipart/form-data",
        )

        self.assertEqual(200, response.status_code)
        subtitle = response.get_json()["data"]["subtitle"]
        self.assertTrue(subtitle["url"].startswith("https://qwk.ccwu.cc/a/cyberstream-cn-assets/"))
        self.assertTrue(subtitle["web_player"]["url"].startswith("https://qwk.ccwu.cc/a/cyberstream-cn-assets/"))
        self.assertEqual("supercdn", subtitle["cdn"]["provider"])
        self.assertEqual("china_all", subtitle["cdn"]["route_profile"])
        self.assertEqual("uploaded", subtitle["cdn"]["assets"]["original"]["status"])
        self.assertEqual("uploaded", subtitle["cdn"]["assets"]["webvtt"]["status"])
        self.assertTrue(any("/original/" in path for path in uploaded_paths))
        self.assertTrue(any("/webvtt/" in path for path in uploaded_paths))

        row = db.session.get(ResourceSubtitle, subtitle["id"])
        self.assertEqual("uploaded", row.subtitle_metadata["cdn"]["status"])
        self.assertEqual("china_all", row.subtitle_metadata["cdn"]["route_profile"])

    def test_manual_upload_extracts_supported_archive(self):
        resource = self._resource()

        response = self.client.post(
            f"/api/v1/resources/{resource.id}/subtitles/upload",
            data={
                "file": (
                    io.BytesIO(self._subtitle_zip()),
                    "manual-subtitles.zip",
                ),
            },
            content_type="multipart/form-data",
        )

        self.assertEqual(200, response.status_code)
        subtitle = response.get_json()["data"]["subtitle"]
        self.assertEqual("manual_upload", subtitle["source"])
        self.assertEqual("ass", subtitle["format"])
        self.assertEqual("feature.ass", subtitle["filename"])
        self.assertTrue(subtitle["upload"]["meta"]["extracted"])

    def test_manual_upload_preserves_archive_size_error_status(self):
        resource = self._resource()
        self.app.config["ONLINE_SUBTITLE_EXTRACTED_MAX_BYTES"] = 8
        buffer = io.BytesIO()
        with zipfile.ZipFile(buffer, "w", compression=zipfile.ZIP_DEFLATED) as archive:
            archive.writestr("large.srt", b"x" * 1024)

        response = self.client.post(
            f"/api/v1/resources/{resource.id}/subtitles/upload",
            data={"file": (io.BytesIO(buffer.getvalue()), "large.zip")},
            content_type="multipart/form-data",
        )

        self.assertEqual(413, response.status_code)
        self.assertEqual(41369, response.get_json()["code"])

    def test_online_bound_subtitle_can_be_set_default_and_removed(self):
        self.app.config["ONLINE_SUBTITLE_SUBHD_ENABLED"] = True
        resource = self._resource()

        with patch(
            "backend.app.services.online_subtitles._load_skill_module",
            side_effect=self._fake_skill_module,
        ):
            first = self.client.post(
                f"/api/v1/resources/{resource.id}/subtitles/online/bind",
                json={"candidate_id": "subhd:abc123", "confirm": True},
            )
            second = self.client.post(
                f"/api/v1/resources/{resource.id}/subtitles/online/bind",
                json={"candidate_id": "subhd:def456", "confirm": True},
            )

        self.assertEqual(200, first.status_code)
        self.assertEqual(200, second.status_code)
        first_id = first.get_json()["data"]["subtitle"]["id"]
        second_id = second.get_json()["data"]["subtitle"]["id"]

        default_response = self.client.post(
            f"/api/v1/resources/{resource.id}/subtitles/{second_id}/default",
        )

        self.assertEqual(200, default_response.status_code)
        default_data = default_response.get_json()["data"]
        self.assertEqual(second_id, default_data["default_subtitle_id"])
        self.assertEqual(second_id, default_data["subtitles"]["default_subtitle_id"])
        self.assertTrue(default_data["subtitle"]["is_default"])

        row = db.session.get(ResourceSubtitle, first_id)
        first_path = Path(self.cache_dir.name) / row.storage_path
        self.assertTrue(first_path.exists())

        delete_response = self.client.delete(
            f"/api/v1/resources/{resource.id}/subtitles/{first_id}",
        )

        self.assertEqual(200, delete_response.status_code)
        delete_data = delete_response.get_json()["data"]
        self.assertTrue(delete_data["removed"])
        self.assertTrue(delete_data["file_deleted"])
        self.assertFalse(first_path.exists())
        self.assertIsNone(db.session.get(ResourceSubtitle, first_id))
        self.assertEqual(1, ResourceSubtitle.query.filter_by(resource_id=resource.id).count())

    def test_unknown_bound_subtitle_remove_returns_not_found(self):
        resource = self._resource()
        subtitle_id = "sub_sidecar"

        response = self.client.delete(f"/api/v1/resources/{resource.id}/subtitles/{subtitle_id}")

        self.assertEqual(404, response.status_code)
        self.assertEqual(40470, response.get_json()["code"])


if __name__ == "__main__":
    unittest.main()
