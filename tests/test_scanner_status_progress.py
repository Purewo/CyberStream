from __future__ import annotations

import sys
import unittest
from unittest.mock import patch

from tests.path_cleaner_test_utils import PROJECT_ROOT

if str(PROJECT_ROOT) not in sys.path:
    sys.path.insert(0, str(PROJECT_ROOT))

from backend.app.services.scanner import CyberScanner


class _DirectorySkippingProvider:
    config = {}

    def list_items(self, path):
        if path == "":
            return [
                {"name": "good", "path": "good", "isdir": True, "size": 0},
                {"name": "bad", "path": "bad", "isdir": True, "size": 0},
            ]
        if path == "good":
            return [
                {
                    "name": "Movie.2024.1080p.mkv",
                    "path": "good/Movie.2024.1080p.mkv",
                    "isdir": False,
                    "size": 1024,
                }
            ]
        if path == "bad":
            raise RuntimeError("upstream blocked this directory")
        return []


class ScannerStatusProgressTests(unittest.TestCase):
    def test_indexing_skips_failed_directory_and_continues(self):
        scanner = CyberScanner()
        scanner._begin_scan_session(current_source="Test Source")
        try:
            with self.assertLogs("backend.app.services.scanner", level="WARNING") as logs:
                files = scanner._phase_1_index(_DirectorySkippingProvider())

            self.assertEqual(["good/Movie.2024.1080p.mkv"], [item["path"] for item in files])
            self.assertTrue(any("skipped directory" in line for line in logs.output))

            scanner._publish_status_snapshot()
            status = scanner.get_status()
            self.assertEqual(1, status["skipped_dirs"])
            self.assertEqual(1, len(status["recent_errors"]))
            self.assertEqual("/bad", status["recent_errors"][0]["path"])
            self.assertIn("upstream blocked", status["recent_errors"][0]["message"])

            scanner._finish_scan_session()
            status = scanner.get_status()
            self.assertEqual("idle", status["status"])
            self.assertEqual(1, status["skipped_dirs"])
            self.assertEqual("/bad", status["recent_errors"][0]["path"])
        finally:
            scanner._finish_scan_session()

    def test_targeted_rescan_keeps_totals_when_every_video_is_known(self):
        scanner = CyberScanner()
        scanner._begin_scan_session(current_source="Archive")
        try:
            provider = _DirectorySkippingProvider()
            files = scanner._phase_1_index(provider, start_path="good")
            with patch("backend.app.services.scanner.db.is_file_processed", return_value=True) as known:
                entities = scanner._phase_2_group(files, source_id=1)
            known.assert_called_once_with(1, "good/Movie.2024.1080p.mkv")
            self.assertFalse(entities)
            scanner._phase_3_process(entities, source_id=1, app_instance=None, provider=provider)
        finally:
            scanner._finish_scan_session()

        status = scanner.get_status()
        self.assertEqual("Archive", status["current_source"])
        self.assertEqual("/good", status["current_path"])
        self.assertTrue(status["total_files_known"])
        for key in ("discovered_files", "total_files", "indexed_dirs"):
            self.assertEqual(1, status[key], key)
        self.assertEqual(0, status["processed_files"])

    def test_finish_clears_active_work_and_next_session_resets_summary(self):
        scanner = CyberScanner()
        scanner._begin_scan_session("Archive")
        try:
            started = scanner.get_status()["started_at"]
            scanner._update_progress(total_items=3, total_items_known=True, processed_items=1,
                                     processed_files=2, total_files=4, total_files_known=True,
                                     indexed_dirs=1, discovered_files=4, current_path="/films")
            scanner._mark_processing_started("task", "Movie", "films/movie.mkv", 1)
        finally:
            scanner._finish_scan_session()

        status = scanner.get_status()
        self.assertEqual(("idle", "idle"), (status["status"], status["phase"]))
        self.assertEqual(("", "", []), (status["current_item"], status["current_file"], status["active_items"]))
        self.assertEqual(started, status["started_at"])
        self.assertEqual((3, 1, 2), (status["total_items"], status["processed_items"], status["processed_files"]))
        self.assertTrue(status["total_items_known"])

        scanner._begin_scan_session("Next")
        try:
            fresh = scanner.get_status()
            self.assertEqual("Next", fresh["current_source"])
            self.assertEqual("", fresh["current_path"])
            for key in ("total_files", "processed_files", "total_items", "processed_items", "indexed_dirs",
                        "discovered_files", "total_items_known", "total_files_known"):
                self.assertFalse(fresh[key], key)
        finally:
            scanner._finish_scan_session()

    def test_group_and_process_progress_fields_are_exposed(self):
        scanner = CyberScanner()
        scanner._begin_scan_session(current_source="Test Source")
        try:
            files = [
                {
                    "name": "Green Planet 1.m2ts",
                    "path": "我的视频/绿色星球/Green Planet 1.m2ts",
                    "size": 1,
                    "isdir": False,
                },
                {
                    "name": "movie.nfo",
                    "path": "我的视频/绿色星球/movie.nfo",
                    "size": 1,
                    "isdir": False,
                },
            ]

            with patch("backend.app.services.scanner.db.is_file_processed", return_value=False):
                raw_entities = scanner._phase_2_group(files, source_id=1)

            scanner._publish_status_snapshot()
            status = scanner.get_status()
            self.assertEqual("grouping", status["phase"])
            self.assertEqual(2, status["total_items"])
            self.assertTrue(status["total_items_known"])
            self.assertEqual(2, status["processed_items"])

            with patch.object(scanner, "_process_single_entity", return_value=None):
                scanner._phase_3_process(raw_entities, source_id=1, app_instance=None, provider=None)

            scanner._publish_status_snapshot()
            status = scanner.get_status()
            self.assertEqual("processing", status["phase"])
            self.assertEqual(1, status["total_items"])
            self.assertTrue(status["total_items_known"])
            self.assertEqual(1, status["processed_items"])
            self.assertEqual(1, status["processed_files"])
            self.assertEqual(0, len(status["active_items"]))
            self.assertEqual("", status["current_item"])
            self.assertEqual("", status["current_file"])
        finally:
            scanner._finish_scan_session()

    def test_progress_snapshot_contains_active_item_details(self):
        scanner = CyberScanner()
        scanner._begin_scan_session(current_source="Test Source")
        try:
            scanner._update_progress(phase="processing", total_items=3, total_items_known=True)
            scanner._mark_processing_started(
                "task-1",
                "The Green Planet (2022)",
                "我的视频/绿色星球/Green Planet 1.m2ts",
                2,
            )
            scanner._publish_status_snapshot()

            status = scanner.get_status()
            self.assertEqual("processing", status["phase"])
            self.assertEqual("The Green Planet (2022)", status["current_item"])
            self.assertEqual("我的视频/绿色星球/Green Planet 1.m2ts", status["current_file"])
            self.assertEqual(1, len(status["active_items"]))
            self.assertEqual("The Green Planet (2022)", status["active_items"][0]["label"])
            self.assertEqual(2, status["active_items"][0]["file_count"])

            scanner._mark_processing_finished("task-1", processed_files=2, processed_items=1)
            scanner._publish_status_snapshot()
            status = scanner.get_status()
            self.assertEqual(1, status["processed_items"])
            self.assertEqual(2, status["processed_files"])
            self.assertEqual(0, len(status["active_items"]))
        finally:
            scanner._finish_scan_session()


if __name__ == "__main__":
    unittest.main()
