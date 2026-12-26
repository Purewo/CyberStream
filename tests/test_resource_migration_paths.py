import ftplib
import os
from types import SimpleNamespace
from unittest.mock import Mock

import pytest
from flask import Flask
from webdav3.exceptions import RemoteResourceNotFound

from backend.app.providers.alist import AListProvider
from backend.app.providers.ftp import FTPProvider
from backend.app.providers.smb import SMBProvider
from backend.app.providers.webdav import WebDAVProvider
from backend.app.services.resource_migration_paths import (
    MigrationPathError,
    MigrationPathScope,
    PrefixMigration,
    check_location_conflicts,
    normalize_migration_path,
)


def local_source(source_id, root):
    return SimpleNamespace(id=source_id, type="local", config={"root_path": str(root)})


@pytest.fixture
def local_scope(tmp_path):
    return MigrationPathScope(local_source(1, tmp_path), ["/"])


@pytest.mark.parametrize("path", [
    "", "/", ".", "old/", "//server/share/movie.mkv", "C:/movie.mkv",
    "https://example.com/movie.mkv", "old/../movie.mkv", "old/./movie.mkv",
    "old/.. /movie.mkv", "old/%252e%252e/movie.mkv", "old/%252fmovie.mkv",
    "old/%255cmovie.mkv", "old/movie%00.mkv", "old/movie\x00.mkv",
    "old/ movie.mkv", "old/movie.mkv ", "old\\movie.mkv",
    "a" * 256, ("a" * 250 + "/") * 2 + "a.mkv",
])
def test_invalid_storage_file_paths(path):
    with pytest.raises(MigrationPathError, match="storage (file )?path"):
        normalize_migration_path(path)


def test_normalization_preserves_provider_filename():
    assert normalize_migration_path("/", directory=True) == ""
    assert normalize_migration_path("/剧集//S01/第 1 集 & [100%] # %20+.mkv") == (
        "剧集/S01/第 1 集 & [100%] # %20+.mkv"
    )


def test_nested_target_is_idempotent_for_root_and_non_root(local_scope):
    from_root = PrefixMigration(local_scope, local_scope, "/", "收藏")
    assert from_root.destination(1, "收藏/原有.mkv") is None
    assert from_root.destination(1, "收藏2/中文.mkv") == "收藏/收藏2/中文.mkv"
    assert from_root.destination(1, "收藏/收藏2/中文.mkv") is None

    nested = PrefixMigration(local_scope, local_scope, "/影视/", "影视/整理")
    assert nested.destination(1, "影视/整理") == "影视/整理/整理"
    assert nested.destination(1, "影视/整理/a.mkv") is None
    assert nested.destination(1, "影视/S02/a.mkv") == "影视/整理/S02/a.mkv"


def test_prefix_boundaries_and_source_id(local_scope):
    rename = PrefixMigration(local_scope, local_scope, "old", "new")
    assert rename.destination(1, "old") is None
    assert rename.destination(1, "old2/movie.mkv") is None
    assert rename.destination(2, "old/movie.mkv") is None
    assert rename.destination(1, "old/sub/movie.mkv") == "new/sub/movie.mkv"
    assert rename.destination(1, "new/sub/movie.mkv") is None
    assert PrefixMigration(local_scope, local_scope, "old", "/old/").destination(1, "old/a") is None


def test_upward_move_rejects_a_destination_that_would_be_moved_again(local_scope):
    move = PrefixMigration(local_scope, local_scope, "film/film", "film")
    assert move.destination(1, "film/film/sub/movie.mkv") == "film/sub/movie.mkv"
    with pytest.raises(MigrationPathError) as error:
        move.destination(1, "film/film/film/movie.mkv")
    assert error.value.reason == "ambiguous_prefix"


def test_cross_source_matches_even_when_path_is_already_under_new_prefix(tmp_path, local_scope):
    target = MigrationPathScope(local_source(2, tmp_path), ["new"])
    move = PrefixMigration(local_scope, target, "/", "new")
    assert move.destination(1, "new/movie.mkv") == "new/new/movie.mkv"
    assert move.destination(2, "new/new/movie.mkv") is None
    sibling = MigrationPathScope(local_source(2, tmp_path), ["new2"])
    with pytest.raises(MigrationPathError) as error:
        PrefixMigration(local_scope, sibling, "/", "new")
    assert error.value.reason == "outside_root"


def test_conflicts_with_batch_and_occupied_target_locations(tmp_path, local_scope):
    # The caller selects occupancy rows for the intended source.
    target = MigrationPathScope(local_source(2, tmp_path), ["new"])
    check_location_conflicts(target, [("a", "new/movie.mkv")], [("a", "/new//movie.mkv")])
    for scope in (target, local_scope):
        with pytest.raises(MigrationPathError) as error:
            check_location_conflicts(scope, [("a", "new/movie.mkv")], [("b", "/new//movie.mkv")])
        assert error.value.reason == "path_conflict"
        with pytest.raises(MigrationPathError) as error:
            check_location_conflicts(scope, [("a", "new/movie.mkv"), ("b", "new/movie.mkv")], [])
        assert error.value.reason == "path_conflict"


def test_check_exists_defaults_to_regular_file_in_local_grant(tmp_path):
    (tmp_path / "films").mkdir()
    (tmp_path / "films" / "影 片 # & 100%.mkv").touch()
    scope = MigrationPathScope(local_source(1, tmp_path), ["films"])
    assert scope.verify_file("/films/影 片 # & 100%.mkv") == "films/影 片 # & 100%.mkv"
    (tmp_path / "films" / "directory.mkv").mkdir()
    for path in ("films/directory.mkv", "films/absent.mkv"):
        with pytest.raises(MigrationPathError) as error:
            scope.verify_file(path)
        assert error.value.reason == "file_not_found"
        assert scope.verify_file(path, check_exists=False) == path
    for path in ("films", "films-extra/movie.mkv", "elsewhere/movie.mkv"):
        with pytest.raises(MigrationPathError) as error:
            scope.verify_file(path, check_exists=False)
        assert error.value.reason == "outside_root"


def test_local_links_are_blocked_even_without_file_check(tmp_path):
    root = tmp_path / "root"
    root.mkdir()
    (root / "films").mkdir()
    outside = tmp_path / "outside"
    outside.mkdir()
    link = root / "films" / "alias"
    if os.name == "nt":
        from _winapi import CreateJunction
        CreateJunction(str(outside), str(link))
    else:
        link.symlink_to(outside, target_is_directory=True)
    scope = MigrationPathScope(local_source(1, root), ["films"])
    with pytest.raises(MigrationPathError) as error:
        scope.verify_file("films/alias/absent.mkv", check_exists=False)
    assert error.value.reason == "outside_root"


def test_smb_aliases_and_case_insensitive_conflicts():
    source = SimpleNamespace(id=8, type="smb", config={"host": "mock.invalid", "share": "media"})
    scope = MigrationPathScope(source, ["Film"])
    with pytest.raises(MigrationPathError) as error:
        scope.verify_file("film/Movie.mkv", check_exists=False)
    assert error.value.reason == "outside_root"
    with pytest.raises(MigrationPathError) as error:
        check_location_conflicts(scope, [("a", "Film/Movie.mkv")], [("b", "film/movie.mkv")])
    assert error.value.reason == "path_conflict"
    for path in ("Film/Folder./Movie.mkv", "Film/NUL.mkv", "Film/Movie.mkv:stream"):
        with pytest.raises(MigrationPathError) as error:
            scope.verify_file(path, check_exists=False)
        assert error.value.reason == "invalid_path"


def test_cloud_scope_uses_mount_relative_path_and_read_only_stat(monkeypatch):
    app = Flask(__name__)
    app.config.update(
        MANAGED_OPENLIST_ENABLED=True,
        MANAGED_OPENLIST_BASE_URL="http://192.0.2.1",
        MANAGED_OPENLIST_TOKEN="mock-token",
    )
    source = SimpleNamespace(id=4, type="115cloud", config={
        "auth_state": "ready", "mount_path": "/cyberstream/115cloud/owned_mount", "openlist_storage_id": 1,
    })
    files = {"中文 # & 100%.mkv": False, "directory.mkv": True}

    def metadata(url, **kwargs):
        assert url.endswith("/api/fs/get")
        mount, _, filename = kwargs["json"]["path"].rpartition("/")
        assert mount == "/cyberstream/115cloud/owned_mount/owned"
        payload = {"code": 404}
        if filename in files:
            payload = {"code": 200, "data": {"is_dir": files[filename]}}
        if filename == "offline.mkv":
            payload = {"code": 500, "message": "private provider detail"}
        return SimpleNamespace(status_code=200, json=lambda: payload)

    post = Mock(side_effect=metadata)
    monkeypatch.setattr("backend.app.storage.authorization.ManagedStorageSession.post", post)
    with app.app_context():
        scope = MigrationPathScope(source, ["owned"])
        assert scope.verify_file("owned/absent.mkv", check_exists=False) == "owned/absent.mkv"
        for path in ("owned2/movie.mkv", "owned/%2e%2e/movie.mkv", "owned/%252foutside.mkv"):
            with pytest.raises(MigrationPathError):
                scope.verify_file(path, check_exists=False)
        post.assert_not_called()
        assert scope.verify_file("/owned/中文 # & 100%.mkv") == "owned/中文 # & 100%.mkv"
        for filename in ("directory.mkv", "missing.mkv"):
            with pytest.raises(MigrationPathError) as error:
                scope.verify_file("owned/" + filename)
            assert error.value.reason == "file_not_found"
        with pytest.raises(MigrationPathError) as error:
            scope.verify_file("owned/offline.mkv")
        assert error.value.reason == "file_check_failed"
        assert "private" not in str(error.value)
        assert post.call_count == 4


def test_ftp_file_check_uses_size_without_download(monkeypatch):
    provider = FTPProvider({"host": "mock.invalid", "root": "/media"})
    ftp = Mock()
    ftp.size.side_effect = [0, ftplib.error_perm("550 File unavailable")]
    monkeypatch.setattr(provider, "_connect", lambda: ftp)
    assert provider.file_exists("films/.file.mkv")
    ftp.voidcmd.assert_called_once_with("TYPE I")
    ftp.size.assert_called_once_with("/media/films/.file.mkv")
    assert not provider.file_exists("films/directory")
    ftp.retrbinary.assert_not_called()


def test_smb_file_check_uses_file_attributes(monkeypatch):
    provider = SMBProvider({"host": "mock.invalid", "share": "media", "root": "/library"})
    connection = Mock()
    connection.getAttributes.side_effect = [
        SimpleNamespace(isDirectory=False),
        SimpleNamespace(isDirectory=True),
    ]
    monkeypatch.setattr(provider, "_connect", lambda: connection)
    assert provider.file_exists("films/file.mkv")
    connection.getAttributes.assert_called_once_with("media", "/library/films/file.mkv", timeout=provider.timeout)
    assert not provider.file_exists("films/directory")
    assert connection.close.call_count == 2


def test_webdav_file_check_and_dot_segment_scope(monkeypatch):
    provider = WebDAVProvider({"host": "mock.invalid", "root": "/media"})
    is_dir = Mock(side_effect=[False, True, RemoteResourceNotFound("missing")])
    monkeypatch.setattr(provider.client, "is_dir", is_dir)
    assert provider.file_exists("films/.file.mkv")
    is_dir.assert_called_once_with("films/.file.mkv")
    assert not provider.file_exists("films/directory")
    assert not provider.file_exists("films/missing.mkv")
    source = SimpleNamespace(id=2, type="webdav", config={"host": "mock.invalid", "root": "/media"})
    scope = MigrationPathScope(source, ["/"])
    with pytest.raises(MigrationPathError) as error:
        scope.verify_file("films/.../movie.mkv", check_exists=False)
    assert error.value.reason == "invalid_path"


def test_storage_browse_keeps_directory_semantics(monkeypatch):
    provider = AListProvider({"base_url": "http://192.0.2.1", "token": "mock-token"})
    monkeypatch.setattr(provider, "_get_entry", lambda path: {"is_dir": path == "folder"})
    assert provider.path_exists("folder")
    assert not provider.path_exists("file.mkv")
    assert provider.file_exists("file.mkv")
    assert not provider.file_exists("folder")
