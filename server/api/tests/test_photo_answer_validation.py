import asyncio

import pytest

from test_agent_runtime_bridge import final, model_server


@pytest.mark.parametrize(('draft', 'expected'), [
    ('교육 장소는 천안캠퍼스입니다.\n\n[그림:498]', '교육 장소는 천안캠퍼스입니다.'),
    ('교육 장소는 천안캠퍼스입니다.\n\n![picture](https://fake.test/photo.png)', '교육 장소는 천안캠퍼스입니다.'),
    ('[그림:498]', '첨부할 이미지를 확인하지 못했어요.'),
])
def test_chat_delivers_text_when_image_reference_is_invalid(model_server, draft, expected):
    from interfaces.http.client import chat

    model_server.replies.append(final(draft))
    account = {'provider': 'ollama', 'model': 'test', 'base_url': 'http://127.0.0.1:11434/v1'}

    answer = asyncio.run(chat._agent_answer('20260001', '교육 자료를 알려줘.', [], account))

    assert answer == expected
    assert len(model_server.requests) == 1


def test_html_figure_uses_its_image_digest_instead_of_ambiguous_local_numbers():
 from api.figures import related_figures
 sha='a'*64;other='b'*64
 images=[{'number':1,'asset_id':2,'sha256':sha},{'number':1,'asset_id':3,'sha256':other}]
 content=f'<figure id="1" data-image-sha256="{sha}"></figure>'
 assert [item['asset_id'] for item in related_figures(images,content)]==[2]
 assert related_figures(images,'<figure id="1"></figure>')==[]

def test_model_sees_bound_asset_reference_instead_of_local_html_figure_number():
 from api.figures import figure_evidence
 sha='a'*64;allowed={}
 result=figure_evidence({'content':f'<figure id="1" data-image-sha256="{sha}"></figure>',
  'related_images':[{'asset_id':27,'sha256':sha,'number':1}]},allowed)
 assert result['content']=='<figure>[그림:27]</figure>'
 assert list(allowed)==[27]

def test_inline_reference_and_picture_block_do_not_duplicate_the_image():
 from api.figures import render_figure_tokens
 answer=render_figure_tokens('자료의 **[그림:2]**입니다.\n\n[그림:2]',{2:{'number':1,'label':'정류장','url':'/api/notice-assets/2/content'}})
 assert '**그림 1**' in answer and answer.count('![')==1
