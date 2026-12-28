"""The dashboard manifest owns Conversations. Discord coordination is opt-in."""
from pathlib import Path

from .coordinator import configured_route


def register(ctx):
    route = configured_route()
    if route is not None:
        skill = Path(__file__).parent / 'skills/coordinator-mode/SKILL.md'
        ctx.register_skill('coordinator-mode', skill, 'Use only in the opted-in Discord coordinator thread.')
        ctx.register_hook('pre_llm_call', route.context)
