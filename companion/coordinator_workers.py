"""Read and steer dispatcher-owned attempts without ordinary session resume."""
import asyncio
import json
import os
import sqlite3
from contextlib import closing
from pathlib import Path

from . import coordinator_board as board
from .history import _message


def _attempt(conn, task_id, session_id):
    task = board._owned(conn, task_id)
    for run, marker, active in board._attempts(conn, task):
        if marker['session_id'] == session_id:
            return run, marker, active
    raise ValueError('Unknown worker session')


def _verify(store, task_id, session_id):
    """Require both sides of the admission: shared board and this profile's owner receipt."""
    from hermes_cli import kanban_db as db
    from hermes_constants import get_hermes_home
    from persistence.core.errors import AuthorityRefusal
    from persistence_assembly import store_location

    with board._connection() as conn:
        run, marker, active = _attempt(conn, task_id, session_id)
    try:
        receipt = store.bindings.receipt(session_id)
        context = json.loads(receipt.policy.get('kanban_json') or '{}')
        expected = dict(board='default', task_id=task_id, run_id=run.id, claim_lock=run.claim_lock,
                        db=str(db.kanban_db_path(board='default').resolve()))
        if (receipt.session_id == session_id and receipt.request_id == marker['request_id']
                and receipt.profile_id == str(get_hermes_home().resolve())
                and marker.get('db') == str((store_location(store.scope) or store.scope.profile_dir).resolve())
                and receipt.policy.get('source') == 'kanban' and isinstance(context, dict)
                and all(context.get(k) == v for k, v in expected.items())):
            return store.bindings.validate_lineage(receipt), run, active
    except (AuthorityRefusal, TypeError, ValueError):
        pass
    raise ValueError('Unknown worker session')


async def inspect_session(workspace, task_id, session_id, before=None):
    from persistence.conversation.messages import TranscriptCursor, TranscriptRead, TranscriptView
    from session_rules.turns import STEER_DISPLAY_KIND, steer_display_text

    history = workspace.history
    store = history._store
    target, _, _ = await asyncio.to_thread(_verify, store, task_id, session_id)
    if before is not None and (not isinstance(before, str) or not before or len(before) > 4096):
        raise ValueError('Invalid history cursor')
    cursor = TranscriptCursor.decode(before) if before else None
    page = await store.aio.messages.read_transcript_page(target, TranscriptRead(
        view=TranscriptView.DISPLAY, latest=True, include_lineage=True,
        limit=100, before_cursor=cursor, tool_preview_chars=1))
    messages = []
    for row in page.rows:
        if row.role == 'user' and row.display_kind == STEER_DISPLAY_KIND:
            words = steer_display_text(row.as_wire_row())
            if words:
                messages.append({'role': 'user', 'text': history._scrub(words)})
            continue
        message = _message(row, history._scrub)
        if message and message['text']:
            messages.append({'role': message['role'], 'text': message['text']})
    return {'messages': messages, 'before': page.next_cursor.encode() if page.next_cursor else None}


def _save(store, task_id, session_id, text):
    from hermes_cli import kanban_db as db
    _, verified, _ = _verify(store, task_id, session_id)
    with board._connection() as conn, db.write_txn(conn):
        run, _, active = _attempt(conn, task_id, session_id)
        if run.id != verified.id or run.claim_lock != verified.claim_lock:
            raise ValueError('Worker attempt changed')
        comment = db.add_comment(conn, task_id, 'user', text)
        if active:
            # Keep the text in one place. A retry gets its own run and cannot drain this queue.
            db._append_event(conn, task_id, 'coordinator_steer',
                             dict(session_id=session_id, comment=comment), run_id=run.id)
            if _ready(conn, task_id, run.id, session_id):
                return {'delivery': 'queued', 'detail': (
                    'Saved as a task comment and queued for the next tool result. '
                    'Delivery depends on the worker reaching that step.')}
    return {'delivery': 'comment', 'detail': (
        'Saved as a task comment. Live delivery is not confirmed.' if active else
        'Saved as a task comment. This worker session is closed and cannot resume outside Kanban.')}


async def steer(workspace, task_id, session_id, text):
    if not isinstance(text, str) or not text.strip():
        raise ValueError('Provide a message')
    return await asyncio.to_thread(_save, workspace.history._store, task_id, session_id, text)


def _ready(conn, task, run, sid):
    return conn.execute("""SELECT 1 FROM task_events WHERE task_id=? AND run_id=?
        AND kind='coordinator_ready' AND json_extract(payload, '$.session_id')=? LIMIT 1""",
        (task, run, sid)).fetchone() is not None


def _pending(conn, task, run, sid):
    return conn.execute("""SELECT e.id, c.body FROM task_events e JOIN task_comments c
        ON c.task_id=e.task_id AND c.id=json_extract(e.payload, '$.comment') AND c.author='user'
        WHERE e.task_id=? AND e.run_id=? AND e.kind='coordinator_steer'
        AND json_extract(e.payload, '$.session_id')=? AND e.id > COALESCE((
            SELECT MAX(json_extract(payload, '$.through')) FROM task_events
            WHERE task_id=? AND run_id=? AND kind='coordinator_picked_up'), 0)
        ORDER BY e.id""", (task, run, sid, task, run)).fetchall()


def register_worker(ctx):
    # Managed workers reject session.steer (gateway.session_busy_controls.correct).
    # Discover the worker at callback time: plugin discovery may precede claim binding.
    ctx.register_hook('pre_llm_call', _worker_start)
    ctx.register_hook('transform_tool_result', _tool_boundary)


def _worker_start(session_id='', platform='', parent_session_id='', **kwargs):
    if platform == 'kanban' and not parent_session_id:
        _exchange(session_id, None)


def _tool_boundary(session_id='', **kwargs):
    """Observe registry tool results without modifying them. Only the bound agent may drain."""
    env = os.environ
    task = env.get('HERMES_KANBAN_TASK')
    if not task or env.get('HERMES_KANBAN_BOARD') != 'default' or not session_id:
        return
    from agent import session_worktrees

    # Hermes binds this ContextVar around tool dispatch. Fail closed if the host
    # changes that integration or the call belongs to a delegate or review fork.
    caller = getattr(session_worktrees, '_calling_agent', None)
    agent = caller.get() if caller is not None else None
    if (getattr(agent, 'session_id', None) != session_id or getattr(agent, 'platform', None) != 'kanban'
            or getattr(agent, '_parent_session_id', None) or getattr(agent, '_persist_disabled', False)):
        return
    _exchange(session_id, agent)


def _exchange(session_id, agent):
    from gateway.session_kanban import _bound_claim_is_live
    from hermes_cli import kanban_db as db

    env = os.environ
    task = env.get('HERMES_KANBAN_TASK')
    if not task or env.get('HERMES_KANBAN_BOARD') != 'default' or not session_id:
        return
    path = env.get('HERMES_KANBAN_DB')
    lock = env.get('HERMES_KANBAN_CLAIM_LOCK')
    raw_run = env.get('HERMES_KANBAN_RUN_ID', '')
    if not path or not lock or not raw_run.isdecimal():
        return
    run = int(raw_run)
    context = dict(task_id=task, run_id=run, db=path, claim_lock=lock)
    # Never bootstrap a database or stall a worker behind a busy board. A missed
    # boundary leaves the comment intact for a later step.
    with closing(sqlite3.connect(Path(path).resolve().as_uri() + '?mode=rw', uri=True,
                                 timeout=0.1, isolation_level=None)) as conn:
        conn.row_factory = sqlite3.Row
        if _ready(conn, task, run, session_id) and not _pending(conn, task, run, session_id):
            return
        with db.write_txn(conn):
            if not _bound_claim_is_live(context):
                return
            try:
                attempt, _, active = _attempt(conn, task, session_id)
            except ValueError:  # A Kanban worker outside this profile's Coordinator.
                return
            if not active or attempt.id != run or attempt.claim_lock != lock:
                return
            if not _ready(conn, task, run, session_id):
                db._append_event(conn, task, 'coordinator_ready', {'session_id': session_id}, run_id=run)
            if agent is None:
                return
            pending = _pending(conn, task, run, session_id)
            if pending and agent.steer('\n'.join(row['body'] for row in pending)):
                db._append_event(conn, task, 'coordinator_picked_up', {'through': pending[-1]['id']}, run_id=run)
