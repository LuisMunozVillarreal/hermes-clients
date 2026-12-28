"""Local Discord coordinator helper. Run as a script with the Hermes interpreter."""
from contextlib import closing
import json
import sys

from coordinator import BOARD, configured_route
from hermes_cli import kanban_db as kb
from hermes_cli.kanban_db_connect import connect


def main():
    route = configured_route()
    if route is None:
        raise SystemExit('Coordinator disabled. Check bridge-coordinator.json in the Hermes profile.')
    if sys.argv[1:] == ['status']:
        print(route.snapshot())
        return
    if sys.argv[1:] not in (['list'], ['start']):
        raise SystemExit('status | list | start < JSON')
    with closing(connect(board=BOARD)) as conn:
        if sys.argv[1] == 'list':
            print(json.dumps(route.linked(conn)))
        else:
            payload = json.load(sys.stdin)
            tid = route.start(conn, payload['key'], payload['title'], payload['body'])
            task = kb.get_task(conn, tid)
            if task is None:
                raise RuntimeError(f'Cannot read back task {tid}')
            print(tid, task.status)


if __name__ == '__main__':
    main()
