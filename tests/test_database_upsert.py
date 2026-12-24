from __future__ import annotations

import sys
import unittest

from tests.path_cleaner_test_utils import PROJECT_ROOT

if str(PROJECT_ROOT) not in sys.path:
    sys.path.insert(0, str(PROJECT_ROOT))

from backend.app import create_app
from backend.app.db.database import MovieDatabaseAdapter
from backend.app.extensions import db
from backend.app.models import MediaResource, Movie, StorageSource


class DatabaseUpsertTests(unittest.TestCase):
    def setUp(self):
        self.app = create_app({
            "TESTING": True,
            "SQLALCHEMY_DATABASE_URI": "sqlite:///:memory:",
        })
        self.ctx = self.app.app_context()
        self.ctx.push()
        db.drop_all()
        db.create_all()

        self.source = StorageSource(name="NAS", type="local", config={"root_path": "/media"})
        db.session.add(self.source)
        db.session.commit()

    def tearDown(self):
        db.session.remove()
        db.drop_all()
        self.ctx.pop()

    def test_upsert_movie_updates_existing_source_path_without_duplicate(self):
        adapter = MovieDatabaseAdapter()
        meta_data = {
            "tmdb_id": "movie/upsert",
            "title": "Upsert Movie",
            "original_title": "Upsert Movie",
            "year": 2026,
            "scraper_source": "TMDB",
        }
        resource_info = {
            "path": "movies/Upsert.Movie.mkv",
            "tech_specs": {"size": 100, "resolution": "1080p"},
            "season": None,
            "episode": None,
            "label": "Movie - 1080p",
        }

        first = adapter.upsert_movie(meta_data, resource_info, self.source.id)
        resource_info["tech_specs"] = {"size": 200, "resolution": "2160p"}
        resource_info["label"] = "Movie - 2160p"
        second = adapter.upsert_movie(meta_data, resource_info, self.source.id)

        resources = MediaResource.query.filter_by(source_id=self.source.id, path=resource_info["path"]).all()
        self.assertEqual("Saved", first["msg"])
        self.assertEqual("Saved", second["msg"])
        self.assertEqual(1, len(resources))
        self.assertEqual(200, resources[0].size)
        self.assertEqual("Movie - 2160p", resources[0].label)

    def test_duplicate_race_recovery_updates_existing_resource(self):
        adapter = MovieDatabaseAdapter()
        movie = Movie(tmdb_id="movie/race", title="Race Movie", original_title="Race Movie", year=2026)
        db.session.add(movie)
        db.session.commit()

        resource = MediaResource(
            movie_id=movie.id,
            source_id=self.source.id,
            path="movies/Race.Movie.mkv",
            filename="Race.Movie.mkv",
            size=100,
            tech_specs={"size": 100},
        )
        db.session.add(resource)
        db.session.commit()

        result = adapter._retry_upsert_existing_resource_after_integrity_error(
            {
                "tmdb_id": "movie/race",
                "title": "Race Movie",
                "original_title": "Race Movie",
                "year": 2026,
                "scraper_source": "TMDB",
            },
            {
                "path": "movies/Race.Movie.mkv",
                "tech_specs": {"size": 300, "resolution": "2160p"},
                "season": None,
                "episode": None,
                "label": "Movie - 2160p",
            },
            self.source.id,
            "movies/Race.Movie.mkv",
        )

        resources = MediaResource.query.filter_by(source_id=self.source.id, path="movies/Race.Movie.mkv").all()
        self.assertEqual("Saved", result["msg"])
        self.assertTrue(result["deduped"])
        self.assertEqual(1, len(resources))
        self.assertEqual(300, resources[0].size)
        self.assertEqual("Movie - 2160p", resources[0].label)

    def test_local_fallback_file_replacement_reuses_existing_episode_resource(self):
        adapter = MovieDatabaseAdapter()
        movie = Movie(tmdb_id="tv/100", title="The Day of the Jackal", original_title="The Day of the Jackal", year=2024)
        db.session.add(movie)
        db.session.commit()

        resource = MediaResource(
            movie_id=movie.id,
            source_id=self.source.id,
            path="shows/The Day of the Jackal/S01E01.AMZN.WEB-DL.mkv",
            filename="S01E01.AMZN.WEB-DL.mkv",
            size=100,
            season=1,
            episode=1,
            tech_specs={"size": 100},
        )
        db.session.add(resource)
        db.session.commit()
        original_resource_id = resource.id

        result = adapter.upsert_movie(
            {
                "tmdb_id": "loc-tv-ghost",
                "title": "Dirty Scanner Title",
                "original_title": "Dirty Scanner Title",
                "year": 2077,
                "scraper_source": "LOCAL_FALLBACK",
            },
            {
                "path": "shows/The Day of the Jackal/S01E01.NOW.WEB-DL.mkv",
                "tech_specs": {"size": 200, "resolution": "1080p"},
                "season": 1,
                "episode": 1,
                "label": "S01E01 - 1080p",
            },
            self.source.id,
        )

        resources = MediaResource.query.filter_by(movie_id=movie.id).all()
        self.assertEqual("Saved", result["msg"])
        self.assertEqual(1, Movie.query.count())
        self.assertEqual(1, len(resources))
        self.assertEqual(original_resource_id, resources[0].id)
        self.assertEqual("shows/The Day of the Jackal/S01E01.NOW.WEB-DL.mkv", resources[0].path)
        self.assertEqual(200, resources[0].size)

        refreshed = db.session.get(Movie, movie.id)
        self.assertEqual("tv/100", refreshed.tmdb_id)
        self.assertEqual("The Day of the Jackal", refreshed.title)

    def test_suspicious_new_upsert_defaults_to_pending_review(self):
        adapter = MovieDatabaseAdapter()

        result = adapter.upsert_movie(
            {
                "tmdb_id": "movie/low-confidence",
                "title": "Low Confidence",
                "original_title": "Low Confidence",
                "year": 2026,
                "description": "overview",
                "cover": "poster",
                "scraper_source": "TMDB",
            },
            {
                "path": "movies/Low.Confidence.mkv",
                "tech_specs": {
                    "size": 100,
                    "resolution": "1080p",
                    "metadata_trace": {
                        "confidence": "low",
                        "scrape_layer": "fallback",
                    },
                },
                "season": None,
                "episode": None,
                "label": "Movie - 1080p",
            },
            self.source.id,
        )

        movie = Movie.query.filter_by(tmdb_id="movie/low-confidence").first()
        self.assertEqual("Saved", result["msg"])
        self.assertEqual(Movie.CATALOG_VISIBILITY_PENDING_REVIEW, movie.catalog_visibility_status)
        visibility = movie.get_catalog_visibility_state()
        self.assertEqual("pending_review", visibility["effective_status"])
        self.assertFalse(visibility["is_visible"])

    def _upsert_fallback(self, number=8810, confidence=0.95, hint=1981, **changes):
        metadata = {
            "tmdb_id": f"movie/{number}",
            "title": "Mad Max 2",
            "year": 1981,
            "cover": "poster",
            "scraper_source": "TMDB",
            **changes,
        }
        path = f"movies/{number}/Mad.Max.2.The.Road.Warrior.1981.mkv"
        result = MovieDatabaseAdapter().upsert_movie(
            metadata,
            {
                "path": path,
                "tech_specs": {
                    "size": 100,
                    "metadata_trace": {"confidence": "high", "scrape_layer": "fallback"},
                },
                "analysis": {
                    "path_cleaning": {"year_hint": hint},
                    "scraping": {"confidence": confidence},
                },
                "season": None,
                "episode": None,
                "label": "Movie",
            },
            self.source.id,
        )
        self.assertEqual("Saved", result["msg"])
        resource = MediaResource.query.filter_by(source_id=self.source.id, path=path).one()
        return db.session.get(Movie, resource.movie_id)

    def test_external_fallback_stays_visible_with_workbench_diagnostic(self):
        movie = self._upsert_fallback()
        self.assertIn("fallback_pipeline_match", [issue["code"] for issue in movie.get_metadata_issues()])
        self.assertEqual(Movie.CATALOG_VISIBILITY_AUTO, movie.catalog_visibility_status)
        self.assertTrue(movie.get_catalog_visibility_state()["is_visible"])
        movie.tmdb_id = ""
        self.assertTrue(movie.should_enter_pending_review())

    def test_external_fallback_accepts_confidence_and_year_boundaries(self):
        movie = self._upsert_fallback(confidence="0.75", hint="1982")
        self.assertEqual(Movie.CATALOG_VISIBILITY_AUTO, movie.catalog_visibility_status)

    def test_fallback_source_does_not_force_pending_status(self):
        movie = self._upsert_fallback(scraper_source="TMDB_FALLBACK")
        self.assertEqual(Movie.CATALOG_VISIBILITY_AUTO, movie.catalog_visibility_status)

    def test_another_resource_with_year_conflict_blocks_fallback_exception(self):
        movie = self._upsert_fallback()
        db.session.add(MediaResource(
            movie_id=movie.id, source_id=self.source.id, path="movies/other.mkv",
            tech_specs={
                "metadata_trace": {"confidence": "high", "scrape_layer": "structured"},
                "analysis": {"path_cleaning": {"year_hint": 1984}},
            },
        ))
        db.session.flush()
        self.assertTrue(movie.should_enter_pending_review())

    def test_suspicious_fallback_still_requires_review(self):
        cases = [
            {"cover": ""}, {"year": None}, {"year": 0},
            {"confidence": 0.749}, {"hint": 1979}, {"hint": "1983"},
            {"scraper_source": "LOCAL_FALLBACK"}, {"scraper_source": "LOCAL_ORPHAN"},
        ]
        for number, changes in enumerate(cases, start=9000):
            with self.subTest(changes=changes):
                movie = self._upsert_fallback(number, **changes)
                self.assertEqual(Movie.CATALOG_VISIBILITY_PENDING_REVIEW, movie.catalog_visibility_status)

    def test_high_confidence_new_upsert_keeps_auto_visibility(self):
        adapter = MovieDatabaseAdapter()

        adapter.upsert_movie(
            {
                "tmdb_id": "movie/high-confidence",
                "title": "High Confidence",
                "original_title": "High Confidence",
                "year": 2026,
                "description": "overview",
                "cover": "poster",
                "scraper_source": "TMDB_STRICT",
            },
            {
                "path": "movies/High.Confidence.mkv",
                "tech_specs": {
                    "size": 100,
                    "resolution": "1080p",
                    "metadata_trace": {
                        "confidence": "high",
                        "scrape_layer": "structured",
                    },
                },
                "season": None,
                "episode": None,
                "label": "Movie - 1080p",
            },
            self.source.id,
        )

        movie = Movie.query.filter_by(tmdb_id="movie/high-confidence").first()
        self.assertEqual(Movie.CATALOG_VISIBILITY_AUTO, movie.catalog_visibility_status)
        self.assertTrue(movie.get_catalog_visibility_state()["is_visible"])


if __name__ == "__main__":
    unittest.main()
