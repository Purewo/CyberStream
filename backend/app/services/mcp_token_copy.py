"""Authenticated encryption for the browser-copyable personal MCP token."""

import hashlib
import hmac
import os
import stat
from pathlib import Path
from tempfile import NamedTemporaryFile

from cryptography.exceptions import InvalidTag
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from flask import current_app

_KEY_SIZE = 32
_NONCE_SIZE = 12
_TAG_SIZE = 16


class TokenCopyKeyUnavailable(Exception):
    pass


def _read_key(path):
    flags = os.O_RDONLY | getattr(os, "O_BINARY", 0) | getattr(os, "O_NOFOLLOW", 0) | getattr(os, "O_NONBLOCK", 0)
    with os.fdopen(os.open(path, flags), "rb") as source:
        info = os.fstat(source.fileno())
        if not stat.S_ISREG(info.st_mode) or (
            os.name == "posix" and (info.st_uid != os.geteuid() or info.st_mode & 0o077)
        ):
            raise TokenCopyKeyUnavailable
        key = source.read(_KEY_SIZE + 1)
    if len(key) != _KEY_SIZE:
        raise TokenCopyKeyUnavailable
    return key


def _create_default_key(path):
    path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    if os.name == "posix":
        info = path.parent.lstat()
        if not stat.S_ISDIR(info.st_mode) or info.st_uid != os.geteuid() or info.st_mode & 0o077:
            raise TokenCopyKeyUnavailable
    name = None
    try:
        with NamedTemporaryFile(dir=path.parent, prefix=".mcp-key-", delete=False) as pending:
            name = Path(pending.name)
            pending.write(AESGCM.generate_key(bit_length=256))
            pending.flush()
            os.fsync(pending.fileno())
        try:
            # Publish a complete file, without replacing a concurrent worker's key.
            os.link(name, path)
        except FileExistsError:
            pass
    finally:
        if name is not None:
            name.unlink(missing_ok=True)
    return _read_key(path)


def _load_key(*, create=False):
    configured = current_app.config.get("MCP_TOKEN_KEY_FILE")
    path = Path(configured or current_app.config["MCP_TOKEN_DEFAULT_KEY_FILE"])
    try:
        try:
            return _read_key(path)
        except FileNotFoundError:
            if create and not configured:
                return _create_default_key(path)
            raise
    except (OSError, ValueError):
        raise TokenCopyKeyUnavailable from None


def _envelope_header(key):
    # A format byte and key identifier let status detect a missing or replaced key.
    return b"\x01" + hashlib.sha256(key).digest()[:16]


def _binding(access, fingerprint):
    return f"cyberstream:mcp-copy:v1:{access.user_id}:{access.scope_key}:{fingerprint}".encode("ascii")


def seal_token_copy(access, fingerprint, token):
    key = _load_key(create=True)
    nonce = os.urandom(_NONCE_SIZE)
    encrypted = AESGCM(key).encrypt(nonce, token.encode("ascii"), _binding(access, fingerprint))
    return _envelope_header(key) + nonce + encrypted


def _copy_material(access):
    blob = access.token_ciphertext
    if not access.token_hash or not blob:
        return None
    try:
        key = _load_key()
    except TokenCopyKeyUnavailable:
        return None
    header = _envelope_header(key)
    if len(blob) <= len(header) + _NONCE_SIZE + _TAG_SIZE or not hmac.compare_digest(blob[:len(header)], header):
        return None
    return key, blob[len(header):]


def has_token_copy(access):
    return _copy_material(access) is not None


def recover_token_copy(access):
    material = _copy_material(access)
    if material is None:
        return None
    key, encrypted = material
    try:
        value = AESGCM(key).decrypt(
            encrypted[:_NONCE_SIZE], encrypted[_NONCE_SIZE:], _binding(access, access.token_hash),
        )
        return value.decode("ascii")
    except (InvalidTag, UnicodeDecodeError):
        return None
