"""Load the adjacent runtime under the plugin loader's namespace, not sys.path."""
from importlib import import_module
from pathlib import Path
import sys

from starlette.datastructures import Headers
from starlette.responses import Response

__path__ = [str(Path(__file__).resolve().parents[1])]
server = import_module(f'{__name__}.companion.server')
router = server.make_router()


class NativePreflight:
    """Only answer client OPTIONS before the Webapp's loopback CORS filter.

    Never handle a data request or opt another Hermes route into cross-origin access.
    The plugin checks owner and bearer authentication on the actual requests.
    """

    def __init__(self, app):
        self.app = app

    async def __call__(self, scope, receive, send):
        if (scope['type'] == 'http' and scope['method'] == 'OPTIONS'
                and scope['path'].startswith('/api/plugins/hermes-clients/v1/')):
            headers = Headers(scope=scope)
            origin = headers.get('origin')
            if origin in server.NATIVE and headers.get('access-control-request-method') in ('GET', 'POST'):
                response = Response(status_code=204, headers={
                    'Access-Control-Allow-Origin': origin,
                    'Access-Control-Allow-Methods': 'GET, POST',
                    'Access-Control-Allow-Headers': 'Authorization, Content-Type',
                    'Vary': 'Origin, Access-Control-Request-Method',
                })
                return await response(scope, receive, send)
        return await self.app(scope, receive, send)


# Live hot-mounts need a Webapp restart for both lifespan and CORS.
web = sys.modules.get('hermes_cli.web_server')
if web is not None and web.app.middleware_stack is None:
    web.app.add_middleware(NativePreflight)
