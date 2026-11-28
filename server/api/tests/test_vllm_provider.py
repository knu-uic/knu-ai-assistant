import asyncio

import httpx
import pytest
from fastapi import HTTPException


def test_reasoning_default_and_explicit_choice_are_model_independent():
    from api.generation_options import generation_options
    for provider in ('ollama', 'lmstudio', 'vllm'):
        assert generation_options(provider, 'arbitrary-new-model') == {'temperature': 0}
        for effort in ('none', 'high'):
            options = generation_options(provider, 'arbitrary-new-model', reasoning_effort=effort)
            assert options['reasoning_effort'] == effort
            assert 'think' not in options


@pytest.mark.parametrize('provider, choice, wire', [
    ('ollama', False, 'none'), ('ollama', True, 'medium'), ('ollama', 'next-level', 'next-level'),
    ('lmstudio', 'off', 'none'), ('lmstudio', 'on', 'medium'), ('lmstudio', 'xhigh', 'xhigh'),
])
def test_discovered_school_reasoning_choice_round_trips(provider, choice, wire):
    from api.generation_options import generation_options
    from api.runtime_settings import load_settings, save_settings
    from interfaces.http.admin import SchoolChatSettings

    value = SchoolChatSettings(provider=provider, model='unfamiliar-model', reasoning_effort=choice)
    save_settings({'school_chat': value.model_dump()})
    stored = load_settings()['school_chat']['reasoning_effort']
    assert type(stored) is type(choice)
    assert stored == choice
    assert generation_options(provider, 'unfamiliar-model', reasoning_effort=stored)['reasoning_effort'] == wire


def test_vllm_config_and_remote_endpoint():
    from api.runtime_settings import save_settings, load_settings
    from interfaces.http.admin import SchoolChatSettings, _validate_school_chat
    from interfaces.http.client.chat import _school_settings
    from api.serving_endpoint import vllm_base_url
    value = SchoolChatSettings(enabled=True, provider='vllm', model='served-alias',
                               base_url='https://inference.example/proxy/v1', reasoning_effort='high')
    _validate_school_chat(value)
    save_settings({'school_chat': value.model_dump()})
    assert load_settings()['school_chat']['provider'] == 'vllm'
    assert _school_settings()['reasoning_effort'] == 'high'
    assert _school_settings()['base_url'] == value.base_url
    assert vllm_base_url('http://10.0.0.8:8000') == 'http://10.0.0.8:8000/v1'
    for url in ('file:///etc', 'https://user:secret@host', 'http://host/v1?key=x'):
        with pytest.raises(HTTPException):
            vllm_base_url(url)


def test_vllm_uses_exact_model_runtime_and_authenticated_remote_catalog(monkeypatch):
    from api import operational_capacity as capacity
    resolved = []
    async def operation(account, action, **fields):
        resolved.append(fields['options'])
        return {'window': min(fields['options']['configuredWindow'] or 65536,
                              fields['options']['runtimeWindow'] or 65536)}
    monkeypatch.setattr(capacity, 'operation', operation)
    account = {'provider': 'vllm', 'model': 'adapter', 'api_key': 'fixture',
               'base_url': 'https://remote.example/prefix/v1'}
    def handler(request):
        assert str(request.url) == account['base_url'] + '/models'
        assert request.headers['authorization'] == 'Bearer fixture'
        return httpx.Response(200, json={'data': [
            {'id': 'different-model', 'max_model_len': 262144},
            {'id': 'base', 'max_model_len': 98304}, {'id': 'adapter', 'parent': 'base'}]})
    async def run():
        async with httpx.AsyncClient(transport=httpx.MockTransport(handler)) as client:
            assert await capacity.resolve_vllm(client, account, configured=131072) == 98304
            account['model'] = 'missing'
            with pytest.raises(HTTPException):
                await capacity.resolve_vllm(client, account)
    asyncio.run(run())
    assert resolved[0]['runtimeWindow'] == 98304
    assert account['_knu_model_revision'] == '98304'


@pytest.mark.parametrize('payload', [None, [], {'data': None}, {'data': 'invalid'}, {'data': [None, 42]}])
def test_invalid_vllm_catalog_is_a_serving_error_not_an_internal_error(payload, monkeypatch):
    from api import operational_capacity as capacity
    async def unexpected_resolve(*args, **kwargs):
        pytest.fail('Invalid catalog must not reach context budget resolution')
    monkeypatch.setattr(capacity, 'resolve', unexpected_resolve)
    async def run():
        async with httpx.AsyncClient(transport=httpx.MockTransport(
                lambda request: httpx.Response(200, json=payload))) as client:
            with pytest.raises(HTTPException) as error:
                await capacity.resolve_vllm(client, {
                    'provider': 'vllm', 'model': 'served-model', 'base_url': 'https://remote.example/v1'})
            assert error.value.status_code == 503
    asyncio.run(run())
