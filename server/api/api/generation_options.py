"""Per-request generation policy; never mutate a user's model configuration."""
import re
from typing import Annotated

from pydantic import StrictBool, StringConstraints, TypeAdapter, ValidationError


ReasoningChoice = StrictBool | Annotated[str, StringConstraints(strict=True, min_length=1, max_length=128)]
_reasoning_choice = TypeAdapter(ReasoningChoice)


def reasoning_off_choice(options: list) -> bool | str | None:
    if any(value is False for value in options):
        return False
    return next((choice for choice in ("off", "none") if choice in options), None)


def validated_reasoning_choice(value) -> bool | str | None:
    try:
        return _reasoning_choice.validate_python(value)
    except ValidationError:
        return None


def generation_options(provider, model, *, schema=None, responses=False, reasoning_effort=None):
    options = {}
    name = model.rsplit('/', 1)[-1].lower()
    if provider in {'ollama', 'lmstudio', 'vllm'}:
        # Unset means server/model default. Tool use must not silently disable reasoning.
        options['temperature'] = 0
    elif provider == 'google':
        options['temperature'] = 0
        if name.startswith('gemini-2.5-flash'):
            options['reasoning_effort'] = 'none'
        elif name.startswith(('gemini-2.5-pro','gemini-3','gemini-4')):
            options['reasoning_effort'] = 'low'
    elif provider in {'openai', 'openai-codex'}:
        # Reasoning controls are model-specific. Older o-series / GPT-5 models
        # cannot all disable reasoning or accept temperature=0.
        supports_none = (re.match(r'^gpt-5\.(?:1|2|4|5|6)(?:$|-)', name)
                         or re.match(r'^gpt-6-(?:sol|luna)(?:$|-)',name))
        if supports_none and not any(tag in name for tag in ('codex','pro','chat')):
            if provider != 'openai-codex':
                options.update(temperature=0)
            options['reasoning' if responses else 'reasoning_effort'] = ({'effort':'none'} if responses else 'none')
        elif name.startswith(('gpt-6-astra','gpt-6.1-sol','o1','o3','o4')):
            options['reasoning' if responses else 'reasoning_effort'] = ({'effort':'low'} if responses else 'low')
        elif not (name.startswith(('gpt-5','gpt-6')) or 'codex' in name):
            if provider != 'openai-codex':
                options['temperature'] = 0
    if reasoning_effort is not None:
        effort = validated_reasoning_choice(reasoning_effort)
        if effort is None:
            raise ValueError('Unsupported reasoning effort')
        # The OpenAI-compatible endpoints encode their native on/off choices as efforts.
        if isinstance(effort, bool):
            if provider != 'ollama':
                raise ValueError('Boolean reasoning control is only supported for Ollama')
            effort = 'medium' if effort else 'none'
        elif provider == 'lmstudio':
            effort = {'off': 'none', 'on': 'medium'}.get(effort, effort)
        options['reasoning' if responses else 'reasoning_effort'] = ({'effort':effort} if responses else effort)
    if schema is not None:
        if responses:
            options['text'] = {'format':{'type':'json_schema', **schema}}
        else:
            options['response_format'] = {'type':'json_schema','json_schema':schema}
    return options


def output_token_options(provider, model, limit, *, responses=False):
    if responses or provider == 'openai-codex':
        return {'max_output_tokens':limit}
    reasoning = re.match(r'^(gpt-[56](?:[.-]|$)|o[134](?:-|$))',model.rsplit('/',1)[-1])
    return {'max_completion_tokens' if provider == 'openai' and reasoning else 'max_tokens':limit}


def google_native_thinking_options(model):
    if model.startswith('gemini-2.5-flash'):
        return {'thinking_budget':0}
    if model.startswith('gemini-2.5-pro'):
        return {'thinking_budget':1024}
    if model.startswith(('gemini-3','gemini-4')):
        return {'thinking_level':'low'}
    return {}
