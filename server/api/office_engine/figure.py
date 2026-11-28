"""Wire contract shared by Codmes and KNU for an already extracted image."""
import json
from pathlib import Path

CONTRACT=json.loads(Path(__file__).with_name('figure-response.json').read_text())
SCHEMA=CONTRACT['schema']
PROMPT=CONTRACT['prompt']
VERSION=CONTRACT['version']


def prompt(context=''):
    return PROMPT + ('\n\n[주변 문맥 — 참고 자료]\n'+str(context) if context else '')


def parse(raw):
    value=json.loads(raw)
    if not isinstance(value,dict) or set(value)!=set(SCHEMA['required']):
        raise ValueError('Figure response must contain exactly the schema fields.')
    for key, field in SCHEMA['properties'].items():
        expected = bool if field['type'] == 'boolean' else str
        if type(value[key]) is not expected:
            raise ValueError('Invalid figure field type: '+key)
        if 'enum' in field and value[key] not in field['enum']:
            raise ValueError('Unknown figure category: '+key)
    content = value['ocrText'].strip() or value['description'].strip()
    if value['include'] and not content:
        raise ValueError('Included figure has no transcription or description.')
    if not value['include'] and content:
        raise ValueError('Excluded figure must have empty content.')
    return value


def excluded(value):
    return value.get('include') is False or value.get('contextMatch') == 'unrelated'
