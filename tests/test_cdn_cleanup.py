from __future__ import annotations

import sys
import unittest
from unittest.mock import patch

import requests

from tests.path_cleaner_test_utils import PROJECT_ROOT

if str(PROJECT_ROOT) not in sys.path:
    sys.path.insert(0, str(PROJECT_ROOT))

from backend.app import create_app
from backend.app.services.cdn_assets import delete_file_from_supercdn
from backend.app.services.cdn_cleanup import execute_cdn_cleanup_assets


class FakeCDNResponse:
    def __init__(self, payload=None, status_code=200, text=""):
        self.payload = payload or {}
        self.status_code = status_code
        self.text = text
        self.content = b"{}"

    def json(self):
        return self.payload


class CDNCleanupTests(unittest.TestCase):
    def setUp(self):
        self.app = create_app({
            "TESTING": True,
            "SQLALCHEMY_DATABASE_URI": "sqlite:///:memory:",
            "SUPERCDN_URL": "http://127.0.0.1:8080",
            "SUPERCDN_TOKEN": "test-token",
            "SUPERCDN_BUCKET": "cyberstream-cn-assets",
        })
        self.ctx = self.app.app_context()
        self.ctx.push()

    def tearDown(self):
        self.ctx.pop()

    @patch("backend.app.services.cdn_assets.requests.request")
    def test_delete_file_calls_object_delete_without_deleting_bucket(self, mock_request):
        proxy = "http://proxy.example.test:8888"
        self.app.config["SUPERCDN_PROXY_URL"] = proxy
        mock_request.return_value = FakeCDNResponse({
            "bucket": "cyberstream-cn-assets",
            "logical_path": "images/movies/movie-1/poster/hash.jpg",
            "deleted_local": True,
            "remote": [{"target": "china_all", "status": "deleted"}],
        })

        result = delete_file_from_supercdn(
            "images/movies/movie-1/poster/hash.jpg",
            bucket="cyberstream-cn-assets",
        )

        self.assertEqual("deleted", result["status"])
        method, url = mock_request.call_args.args
        self.assertEqual("DELETE", method)
        self.assertEqual(
            "http://127.0.0.1:8080/api/v1/asset-buckets/cyberstream-cn-assets/objects",
            url,
        )
        self.assertEqual({
            "path": "images/movies/movie-1/poster/hash.jpg",
            "delete_remote": "true",
        }, mock_request.call_args.kwargs["params"])
        self.assertEqual({"http": proxy, "https": proxy}, mock_request.call_args.kwargs["proxies"])
        self.assertFalse(mock_request.call_args.kwargs["allow_redirects"])
        mock_request.assert_called_once()

    @patch("backend.app.services.cdn_assets.requests.request")
    def test_delete_file_treats_missing_object_as_idempotent(self, mock_request):
        mock_request.return_value = FakeCDNResponse(
            {"error": "bucket object not found"},
            status_code=404,
            text="not found",
        )

        result = delete_file_from_supercdn(
            "subtitles/resources/resource-1/subtitle-1/original/hash.srt",
            bucket="cyberstream-cn-assets",
        )

        self.assertEqual("not_found", result["status"])
        self.assertIsNone(result["error"])

    @patch("backend.app.services.cdn_assets.requests.request")
    def test_delete_file_can_use_recorded_bucket_when_default_bucket_missing(self, mock_request):
        self.app.config["SUPERCDN_BUCKET"] = ""
        mock_request.return_value = FakeCDNResponse({
            "bucket": "old-bucket",
            "logical_path": "images/movies/movie-1/poster/hash.jpg",
            "deleted_local": True,
        })

        result = delete_file_from_supercdn(
            "images/movies/movie-1/poster/hash.jpg",
            bucket="old-bucket",
        )

        self.assertEqual("deleted", result["status"])
        self.assertEqual(
            "http://127.0.0.1:8080/api/v1/asset-buckets/old-bucket/objects",
            mock_request.call_args.args[1],
        )

    @patch("backend.app.services.cdn_cleanup.delete_file_from_supercdn")
    def test_execute_cleanup_deduplicates_exact_bucket_paths(self, mock_delete):
        mock_delete.return_value = {
            "provider": "supercdn",
            "bucket": "cyberstream-cn-assets",
            "logical_path": "images/movies/movie-1/poster/hash.jpg",
            "status": "deleted",
        }

        result = execute_cdn_cleanup_assets([
            {
                "provider": "supercdn",
                "bucket": "cyberstream-cn-assets",
                "logical_path": "images/movies/movie-1/poster/hash.jpg",
                "references": [{"kind": "movie_image"}],
            },
            {
                "provider": "supercdn",
                "bucket": "cyberstream-cn-assets",
                "logical_path": "images/movies/movie-1/poster/hash.jpg",
                "references": [{"kind": "movie_image"}],
            },
        ])

        self.assertEqual("completed", result["status"])
        self.assertEqual(1, result["summary"]["total"])
        self.assertEqual(1, mock_delete.call_count)


    @patch("backend.app.services.cdn_assets.requests.request")
    def test_invalid_bucket_path_or_remote_flag_never_reaches_the_transport(self, mock_request):
        for bucket in ("../other", "old-bucket/objects", "foo%2fbar", "", " padded"):
            with self.subTest(bucket=bucket):
                self.assertEqual("failed", delete_file_from_supercdn("poster.jpg", bucket=bucket)["status"])
        for logical_path in ("", ".", "..", "/poster.jpg", "one/../two.jpg", "one//two.jpg",
                             "one/two.jpg/", "https://cdn.example/x", "a/*", "a/..%2fxx", "a\\x", "one/x.jpg "):
            with self.subTest(logical_path=logical_path):
                self.assertEqual("failed", delete_file_from_supercdn(logical_path)["status"])
        result = delete_file_from_supercdn("poster.jpg", delete_remote="false")
        self.assertEqual("supercdn_invalid_delete_remote", result["error"]["code"])
        mock_request.assert_not_called()

    @patch("backend.app.services.cdn_assets.requests.request")
    def test_cleanup_keeps_paths_exact_preserves_references_and_reports_mixed_outcomes(self, mock_request):
        target = "images/poster.jpg"
        mock_request.return_value = FakeCDNResponse({
            "bucket": "bucket-one", "logical_path": target, "deleted_local": True,
        })
        result = execute_cdn_cleanup_assets([
            {"bucket": "bucket-one", "logical_path": target, "references": [{"kind": "first"}]},
            {"bucket": "bucket-one", "logical_path": target, "references": [{"kind": "second"}]},
            {"bucket": "bucket-one", "logical_path": f"/{target}"},
            {"bucket": "bucket-two", "logical_path": target},
        ], delete_remote=False)
        self.assertEqual("partial", result["status"])
        self.assertEqual({"total": 3, "deleted": 1, "not_found": 0, "failed": 2}, result["summary"])
        self.assertEqual([{"kind": "first"}, {"kind": "second"}], result["items"][0]["references"])
        self.assertEqual(["bucket-one", "bucket-two"], [
            call.args[1].split("/")[-2] for call in mock_request.call_args_list
        ])
        self.assertTrue(all(call.kwargs["params"]["path"] == target
                            and call.kwargs["params"]["delete_remote"] == "false"
                            for call in mock_request.call_args_list))

    @patch("backend.app.services.cdn_assets.requests.request")
    def test_cleanup_reports_unexpected_upstream_outcomes_without_retry(self, mock_request):
        target = "images/poster.jpg"
        payload = {"bucket": "old-bucket", "logical_path": target, "deleted_local": True}
        cases = [
            (FakeCDNResponse(payload, 307), "failed", "supercdn_request_failed"),
            (FakeCDNResponse({"error": "bucket not found"}, 404), "failed", "supercdn_request_failed"),
            (FakeCDNResponse({"error": "private-upstream-detail"}, 403), "failed", "supercdn_request_failed"),
            (FakeCDNResponse({}, 200), "failed", "supercdn_invalid_delete_response"),
            (FakeCDNResponse({**payload, "logical_path": "another.jpg"}), "failed", "supercdn_invalid_delete_response"),
            (FakeCDNResponse({**payload, "remote": [{"status": "failed"}]}), "partial", "supercdn_remote_delete_unconfirmed"),
            (requests.Timeout("private-upstream-detail"), "failed", "supercdn_delete_timeout"),
        ]
        for response, status, code in cases:
            with self.subTest(code=code, status=status):
                mock_request.reset_mock()
                mock_request.return_value = response
                mock_request.side_effect = response if isinstance(response, Exception) else None
                result = delete_file_from_supercdn(target, bucket="old-bucket")
                self.assertEqual(status, result["status"])
                self.assertEqual(code, result["error"]["code"])
                self.assertNotIn("private-upstream-detail", str(result))
                mock_request.assert_called_once()


if __name__ == "__main__":
    unittest.main()
