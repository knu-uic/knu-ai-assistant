import asyncio
from copy import deepcopy
import pytest
from api.document_contracts import CurriculumLookupArguments
from interfaces.mcp import server
from adapters.knu_execution_state import curriculum_execution_state


def result(year,pages):
    return {'status':'ok','admission_year':year,'pages':pages,'offset':0,
            'total':len(pages),'returned':len(pages),'next_offset':None,
            'text_chars':sum(len(p['content'])for p in pages)}

@pytest.mark.parametrize('extra',[False,True])
def test_shared_cohort_page_is_charged_once_even_when_the_budget_is_exhausted(monkeypatch,extra):
    shared={'content_id':9,'page_number':3,'source_sha256':'a'*64,'content':'가'*1500}
    years=[2020,2021,2022]+([2023]if extra else[])
    monkeypatch.setattr(server,'get_curriculum_pages',lambda _,year,**kw:result(year,[dict(shared)]if year!=2023 else[{'content_id':10,'content':'나'*600}]))
    args=CurriculumLookupArguments(admission_years=years,max_chars=1500)
    value=asyncio.run(server._curriculum_documents(args,{'department':'컴퓨터공학과'}))
    assert value['returned']==1 and value['text_chars']==1500
    assert value['pages'][0]['queried_admission_years']==[2020,2021,2022]
    assert value['found_years']==[2020,2021,2022]
    assert value['missing_years']==[]
    assert value['pending_years']==([2023]if extra else[])
    assert value['coverage_complete']is(not extra)
    assert [x['page_indices']for x in value['year_results'][:3]]==[[0],[0],[0]]
    assert [x['next_offset']for x in value['year_results'][:3]]==[None,None,None]
    state=curriculum_execution_state(value,args,'컴퓨터공학과')
    assert state['completed']==[2020,2021,2022] and state['pending']==([2023]if extra else[])

@pytest.mark.parametrize('change',[{'content_id':10},{'page_number':4},{'source_sha256':'b'*64},
    {'content':'나'*1000},{'admission_year_end':2023}])
def test_different_sources_versions_pages_and_ranges_are_never_merged(monkeypatch,change):
    base={'content_id':9,'page_number':3,'source_sha256':'a'*64,'admission_year_end':2022,'content':'가'*1000}
    monkeypatch.setattr(server,'get_curriculum_pages',lambda _,year,**kw:result(year,[dict(base)if year==2020 else{**base,**change}]))
    args=CurriculumLookupArguments(admission_years=[2020,2021],max_chars=3000)
    value=asyncio.run(server._curriculum_documents(args,{'department':'컴퓨터공학과'}))
    assert value['returned']==2 and value['text_chars']==2000 and value['coverage_complete']
    assert [p['queried_admission_years']for p in value['pages']]==[[2020],[2021]]


def test_trimming_shared_pages_retains_every_alias_and_the_earliest_unread_offset():
    value={'status':'ok','requested_years':[2020,2021],'found_years':[2020,2021],
        'pending_years':[],'missing_years':[],'coverage_complete':True,'offset':2,
        'next_queries':[{'admission_year':2020,'offset':8},{'admission_year':2021,'offset':8}],
        'pages':[{'content_id':1,'content':'a'*1000,'queried_admission_years':[2020,2021]},
                 {'content_id':2,'content':'b'*1000,'queried_admission_years':[2020,2021]}],
        'year_results':[{'admission_year':y,'status':'ok','returned':2,'page_indices':[0,1]}for y in [2020,2021]]}
    original=deepcopy(value)
    async def fits(v):return sum(len(p['content'])for p in v['pages'])<=1200
    trimmed=asyncio.run(server._fit_curriculum_evidence(value,fits))
    assert value==original
    assert trimmed['found_years']==[2020,2021] and trimmed['pending_years']==[2020,2021]
    assert trimmed['missing_years']==[] and trimmed['returned']==1
    assert trimmed['next_queries']==[{'admission_year':y,'offset':3}for y in [2020,2021]]
    assert [p['admission_year']for p in trimmed['omitted_pages']]==[2020,2021]
    assert [r['page_indices']for r in trimmed['year_results']]==[[0],[0]]
    assert all(r['next_offset']==3 and r['returned']==1 for r in trimmed['year_results'])


def test_a_removed_shared_page_makes_all_its_cohorts_pending():
    value={'status':'ok','requested_years':[2020,2021,2022],'found_years':[2020,2021,2022],
        'pending_years':[],'missing_years':[],'coverage_complete':True,'next_queries':[],
        'pages':[{'content_id':1,'content':'a'*1000,'queried_admission_years':[2020]},
                 {'content_id':2,'content':'b'*1000,'queried_admission_years':[2021,2022]}]}
    async def fits(v):return len(v['pages'])<=1
    trimmed=asyncio.run(server._fit_curriculum_evidence(value,fits))
    assert trimmed['found_years']==[2020] and trimmed['pending_years']==[2021,2022]
    assert trimmed['next_queries']==[{'admission_year':y,'offset':0}for y in [2021,2022]]
    assert not trimmed['coverage_complete'] and not trimmed['missing_years']
