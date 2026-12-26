"""Apply personal resource exclusions to request-scoped catalogue reads."""

from flask import request
from sqlalchemy import event, false, select, true
from sqlalchemy.orm import Session, with_loader_criteria

from backend.app.models import MediaResource, UserHiddenResource
from backend.app.security import is_admin_request, personal_resource_view_user_id


def _visible_resource(resource, user_id):
    # A missing scope must never grant an ordinary account access.
    grants = true() if is_admin_request() else getattr(request, "catalog_resource_filter", false())
    return grants & ~select(UserHiddenResource.user_id).where(
        UserHiddenResource.user_id == user_id,
        UserHiddenResource.resource_id == resource.id,
    ).correlate_except(UserHiddenResource).exists()


def personal_resource_filter():
    """Also apply inside embedded EXISTS queries, which ORM loader criteria skip."""
    user_id = personal_resource_view_user_id()
    return true() if user_id is None else _visible_resource(MediaResource, user_id)


@event.listens_for(Session, "do_orm_execute")
def _filter_personal_resources(state):
    if not state.is_select or state.execution_options.get("include_hidden_resources"):
        return
    user_id = personal_resource_view_user_id()
    if user_id is not None:
        state.statement = state.statement.options(with_loader_criteria(
            MediaResource, _visible_resource(MediaResource, user_id), include_aliases=True,
            propagate_to_loaders=False,
        ))
