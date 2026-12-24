"""Ownership and session revocation checks for personal cloud offline tasks."""

from datetime import datetime, timedelta

from sqlalchemy import exists, update

from backend.app.extensions import db
from backend.app.models import CloudOfflineTask, StorageSource, User
from backend.app.services.audit import record_audit
from backend.app.services.magnet_offline import MagnetOfflineError


def check_offline_principal(user_id, session_version, source_id):
    user = db.session.get(User, user_id, populate_existing=True)
    if not user or not user.is_enabled or int(user.session_version) != session_version:
        raise MagnetOfflineError("Account login expired or was revoked", "session_revoked", 401)
    source = db.session.get(StorageSource, source_id, populate_existing=True)
    if source is None or source.owner_user_id != user_id:
        raise MagnetOfflineError("Source not found", "source_access_revoked", 404)


def finish_offline_task(task, data, status, reason=None):
    task.status = status
    task.upstream_task_id = data.get("task_id")
    task.path = data.get("path")
    task.reason = reason
    task.finished_at = datetime.utcnow()
    # Never persist a magnet, signed URL, Cookie or complete upstream response.
    record_audit("storage.offline_download", target_type="cloud_offline_task", target_id=task.id,
                 outcome=status, details={"source_id": task.source_id, "reason": reason})
    db.session.commit()


def bind_offline_source_owner(source, user):
    if not user.is_enabled:
        raise MagnetOfflineError("Target account is disabled", "account_disabled", 409)
    active = exists().where(
        CloudOfflineTask.source_id == source.id,
        CloudOfflineTask.status == "running",
        CloudOfflineTask.created_at >= datetime.utcnow() - timedelta(minutes=2),
    )
    previous = source.owner_user_id
    changed = db.session.execute(
        update(StorageSource)
        .where(StorageSource.id == source.id, StorageSource.owner_user_id == previous, ~active)
        .values(owner_user_id=user.id)
    )
    if changed.rowcount != 1:
        db.session.rollback()
        raise MagnetOfflineError("Source ownership changed or an offline request is running", "source_busy", 409)
    record_audit("storage.offline_owner.update", target_type="storage_source", target_id=source.id,
                 details={"previous_owner_user_id": previous, "owner_user_id": user.id})
    db.session.commit()
