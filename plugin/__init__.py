"""The desktop workspace supplies the coordinator context on each submission."""
from pathlib import Path


def register(ctx):
    from .companion.coordinator_workers import register_worker

    register_worker(ctx)
    ctx.register_skill('coordinator-mode', Path(__file__).parent / 'skills/coordinator-mode/SKILL.md',
                       'Use only in the Hermes Clients desktop Coordinator.')
