import pytest
from pydantic import ValidationError
from api.editorial import CurriculumEdit


@pytest.mark.parametrize('period', [
    {'kind':'application','starts_on':'2026-02-30'},
    {'kind':'application','starts_on':'2026-10-23','ends_on':'2026-10-01'},
    {'kind':'event'},
])
def test_metadata_rejects_invalid_periods(period):
    from api.editorial import NoticeMetadataEdit
    with pytest.raises(ValidationError): NoticeMetadataEdit(periods=[period])


def test_metadata_preserves_evidence_and_validates_targets():
    from api.editorial import NoticeMetadataEdit
    value=NoticeMetadataEdit(posted_at='2026-10-06',audiences=[{'kind':'grade','value':'3학년','source_text':'3학년 대상'}],
        periods=[{'kind':'application','ends_on':'2026-10-23','inferred_year':True}],application={'method':'온라인','evidence':{'method':'온라인 접수'}})
    assert value.model_dump(mode='json')['posted_at']=='2026-10-06'
    assert value.audiences[0].source_text=='3학년 대상'
    with pytest.raises(ValidationError): NoticeMetadataEdit(audiences=[{'kind':'grade','value':' '}])
