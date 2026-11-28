"""Readable legacy examples encoded into the region JSON contract."""
import json,re

def page_json(markdown):
    end='[문서 전사 끝]'
    if not markdown.strip().endswith(end):return markdown
    value=markdown.strip()[:-len(end)].strip()
    blocks=[];position=0;actions={}
    pattern=re.compile(r'^\[그림 (\d+)\]\n([\s\S]*?)^\[그림 \1 끝\]',re.M)
    for m in pattern.finditer(value):
        before=value[position:m.start()].strip()
        if before:blocks.append({'type':'text','region_id':None,'text':before,'description':''})
        body=m[2];region=re.search(r'<!--\s*region:([^ ]+)\s*-->',body)
        key=region[1] if region else None
        body=re.sub(r'<!--[^>]*-->','',body)
        original,_,description=body.partition('[그림 설명]')
        blocks.append({'type':'figure','region_id':key,'text':original.replace('[그림 원문]','').strip(),'description':description.strip()})
        if key:actions[key]='include'
        position=m.end()
    after=value[position:].strip()
    for key in re.findall(r'<!--\s*skip:([^ ]+)\s*-->',after):actions[key]='exclude'
    after=re.sub(r'<!--[^>]*-->','',after).strip()
    if after and after!='[빈 페이지]':blocks.append({'type':'text','region_id':None,'text':after,'description':''})
    return json.dumps({'complete':True,'blank':value=='[빈 페이지]','blocks':blocks,'region_actions':actions},ensure_ascii=False)
