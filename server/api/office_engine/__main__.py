"""JSON stdin bridge for local callers. No arbitrary code execution."""
import json
from pathlib import Path
import sys
from . import extract,inspect,write


def main():
    request=json.load(sys.stdin);action=request.pop('action')
    if action=='inspect':result=inspect(request['input'],request.get('assets_dir'))
    elif action in ('create','edit'):
        result=write(request['output'],request.get('operations',[]),source=request.get('input') if action=='edit' else None,
            document_type=request.get('document_type'),expected_sha256=request.get('expected_sha256'),
            overwrite=request.get('overwrite',False),render=request.get('render',True))
    elif action in ('extract','render'):
        source=Path(request['input']);result=extract(source.read_bytes(),source.name,request['assets_dir'],render=True)
    else:raise ValueError('Unknown Office action.')
    print(json.dumps({'ok':True,'result':result},ensure_ascii=False))


if __name__=='__main__':
    try:main()
    except Exception as error:
        print(json.dumps({'ok':False,'error':str(error),'type':type(error).__name__},ensure_ascii=False));sys.exit(1)
