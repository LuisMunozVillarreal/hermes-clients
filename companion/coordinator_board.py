"""Keep desktop topics on the native board, scoped to this Bridge profile."""
from contextlib import closing
from hashlib import sha256


def _owner():
    from hermes_constants import get_hermes_home
    return 'bridge:' + sha256(str(get_hermes_home().resolve()).encode()).hexdigest()[:24]


def _connection():
    from hermes_cli.kanban_db_connect import connect
    return closing(connect(board='default'))


def _owned(conn, task_id):
    from hermes_cli import kanban_db as db
    task = db.get_task(conn, task_id)
    if not task or task.status == 'archived' or task.created_by != _owner():
        raise ValueError('Unknown coordinator topic')
    return task


def create(text, run, key):
    from hermes_cli import kanban_db as db
    from hermes_constants import get_hermes_home, profile_name_for_home
    if not text.strip() or not key or type(run) is not bool:
        raise ValueError('Provide a topic and its starting state')
    home = get_hermes_home().resolve()
    profile = profile_name_for_home(home) or 'default'
    with _connection() as conn:
        return db.create_task(conn, title=text.strip().splitlines()[0][:120], body=text,
                              created_by=_owner(), assignee=profile, triage=not run,
                              board='default', idempotency_key=f'{_owner()}:{key}')


def start(task_id):
    from hermes_cli import kanban_db as db
    with _connection() as conn:
        task = _owned(conn, task_id)
        if task.status == 'triage':
            db.specify_triage_task(conn, task_id, author='coordinator')
        if _owned(conn, task_id).status == 'todo':
            ok, reason = db.promote_task(conn, task_id, actor='coordinator')
            if not ok:
                raise ValueError(reason)
        elif _owned(conn, task_id).status not in ('ready', 'running'):
            raise ValueError('Only planned topics can be started')


def comment(task_id, text):
    from hermes_cli import kanban_db as db
    with _connection() as conn:
        _owned(conn, task_id)
        return db.add_comment(conn, task_id, 'user', text)


def list_tasks():
    from hermes_cli import kanban_db as db
    with _connection() as conn:
        tasks = []
        for row in conn.execute("SELECT id FROM tasks WHERE created_by=? AND status!='archived' ORDER BY rowid", (_owner(),)):
            task = db.get_task(conn, row[0])
            if not task:
                continue
            detail = task.result or ''
            if task.status in ('blocked', 'done'):
                kind = 'blocked' if task.status == 'blocked' else 'completed'
                event = max((e for e in db.list_events(conn, task.id) if e.kind == kind),
                            key=lambda e: e.id, default=None)
                data = event.payload if event and isinstance(event.payload, dict) else {}
                if kind == 'blocked':
                    detail = data.get('question') or data.get('reason') or task.last_failure_error
                else:
                    detail = detail or data.get('summary')
            brief = task.body or task.title
            tasks.append(dict(task_id=task.id, title=task.title, status=task.status,
                              text=f'{brief}\n\n{detail}' if detail else brief,
                              worker=(task.assignee or '') if task.status == 'running' else '',
                              updates=[c.body for c in db.list_comments(conn, task.id)]))
        return tasks
