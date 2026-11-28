from tools.evaluate_keyword_policy import annotate_changes, gold_rank


def test_evaluation_distinguishes_candidate_damage_from_post_rank_damage():
    policies = [
        {'boost':0,'margin':0,'selected_gold_rank':1,'top1_gold':True},
        {'boost':.03,'margin':0,'selected_gold_rank':3,'top1_gold':False},
        {'boost':.05,'margin':.03,'selected_gold_rank':None,'top1_gold':False},
    ]
    annotate_changes(policies)
    assert not policies[0]['top1_lost_vs_zero']
    assert all(p['top1_lost_vs_zero'] and p['gold_demoted_vs_zero'] for p in policies[1:])


def test_gold_marker_requires_both_source_sheet_and_values_in_the_same_chunk():
    rows = [
        {'source':{'sheet_name':'unrelated'},'content':'본교 U141400001'},
        {'source':{'sheet_name':'campus'},'content':'본교'},
        {'source':{'sheet_name':'campus'},'content':'본교 U141400001'},
    ]
    assert gold_rank(rows, {'sheet':'campus','contains':['본교','U141400001']}) == 3


def test_gold_marker_cannot_match_the_same_words_in_a_different_notice():
    rows = [
        {'url':'other', 'content_id':1, 'source':{}, 'content':'신청 마감 10월 20일'},
        {'url':'target', 'content_id':2, 'source':{}, 'content':'신청 마감 10월 20일'},
    ]
    assert gold_rank(rows, {'url':'target','contains':['10월 20일']}) == 2
    assert gold_rank(rows, {'content_id':2,'contains':['10월 20일']}) == 2
