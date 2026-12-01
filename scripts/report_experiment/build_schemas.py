"""Generate the committed, provider-neutral report contracts. No API calls."""
import json
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
RESOURCES = ROOT / 'backend/src/main/resources/report'


def obj(properties):
    return dict(type='object', properties=properties, required=list(properties), additionalProperties=False)


def array(items, **constraints):
    return dict(type='array', items=items, **constraints)


def follow_up_group(text, identifier, draft):
    request = obj({'messageId': identifier, 'quote': text, 'reexplanation': {'type': 'boolean'}})
    question_fields = {'requests': array(request, minItems=1)}
    if draft:
        question_fields['answerSegmentIds'] = array(identifier)
    return obj({'title': text, 'questions': array(obj(question_fields), minItems=1),
                'kind': {'type': 'string', 'enum': ['DRAFT', 'PREPARATION']},
                'text': text, 'segmentIds': array(identifier)})


def legacy_contracts():
    text = {'type': 'string', 'minLength': 1}
    window = obj({'startAt': {'type': 'string', 'format': 'date-time'},
                  'endAt': {'type': 'string', 'format': 'date-time'}})
    identifier = {'type': 'integer', 'minimum': 1}
    evidence = {'anyOf': [
        obj({'type': {'enum': ['CHAT_MESSAGE', 'STT_SEGMENT', 'POLL_RESULT'], 'type': 'string'}, 'id': identifier}),
        obj({'optionIds': array(identifier, minItems=1), 'type': {'type': 'string', 'enum': ['POLL_RESULT']},
             'id': identifier})]}
    evidence_ref = {'$ref': '#/$defs/evidence'}
    window_ref = {'$ref': '#/$defs/window'}
    leaf = dict(text=text, evidence=array(evidence_ref, minItems=1), relatedWindows=array(window_ref, minItems=1))
    regular = obj({**leaf, 'perspectives': array(obj(leaf), maxItems=0)})
    opposing = obj({'perspectives': array(obj(leaf), minItems=2), 'text': text,
                    'evidence': array(evidence_ref, maxItems=0), 'relatedWindows': array(window_ref, maxItems=0)})
    overview = obj({k: array({'$ref': '#/$defs/item'}, maxItems=3)
                    for k in ('mainInterests', 'reviewPoints', 'suggestions')})
    draft_follow_up = obj({'reviewedChatIds': array(identifier),
                           'groups': array(follow_up_group(text, identifier, draft=True))})
    draft = obj({'overview': overview, 'followUp': draft_follow_up})
    draft['$defs'] = {'item': {'anyOf': [regular, opposing]}, 'evidence': evidence, 'window': window}
    final_leaf = {**leaf, 'limitations': array(text)}
    final_item = {'anyOf': [
        obj({**final_leaf, 'perspectives': array(obj(final_leaf), maxItems=0)}),
        obj({**final_leaf, 'perspectives': array(obj(final_leaf), minItems=2)})]}
    # Timeline records are server-owned domain payloads; their API schemas remain in their domains.
    record_list = array({'type': 'object'})
    timeline = obj({**window['properties'], **{k: record_list for k in
        ('sttSegments', 'sttGaps', 'chatMessages', 'understandingChecks', 'audienceOpinions', 'polls')}})
    final_groups = array(follow_up_group(text, identifier, draft=False), minItems=1)
    final_follow_up = {'anyOf': [
        obj({'status': {'type': 'string', 'const': 'CANDIDATES'}, 'groups': final_groups}),
        obj({'status': {'type': 'string', 'enum': ['NO_QUESTIONS', 'ALL_ANSWERED', 'UNAVAILABLE']},
             'groups': array({}, maxItems=0)})]}
    final = obj({'overview': overview, 'followUp': final_follow_up, 'timeline': array(timeline),
                 'dataLimitations': array(text), 'evidencePolicy': text})
    final['$defs'] = {'item': final_item, 'evidence': evidence, 'window': window}
    return draft, final


def contracts():
    legacy_draft, final = legacy_contracts()
    text = {'type': 'string', 'minLength': 1}
    identifier = {'type': 'integer', 'minimum': 1}
    evidence = obj({'type': {'type': 'string', 'enum': ['CHAT_MESSAGE', 'STT_SEGMENT', 'POLL_RESULT']},
                    'id': identifier})
    note = obj({'text': text, 'evidence': array(evidence, minItems=1)})
    audience_evidence = obj({'type': {'type': 'string', 'enum': ['CHAT_MESSAGE', 'POLL_RESULT']}, 'id': identifier})
    audience_response = {'anyOf': [obj({'text': text, 'evidence': array(audience_evidence, minItems=1)}),
                                    {'type': 'null'}]}
    summary = obj({'text': text, 'segmentIds': array(identifier, minItems=1)})
    review = {'summary': array(summary), 'evaluation': obj({'understood': array(note), 'difficult': array(note)}),
              'plans': array(note, maxItems=3), 'audienceResponse': audience_response}
    follow_up = legacy_draft['properties']['followUp']
    group = follow_up['properties']['groups']['items']
    group['properties']['suggestion'] = text
    group['required'].append('suggestion')
    draft = obj({'review': obj(review), 'followUp': follow_up})
    repeated = obj({'title': text, 'requestIds': array(identifier, minItems=2),
                    'participantCount': identifier, 'answerSegmentIds': array(identifier), 'suggestion': text})
    # Both earlier completed reports and provider jobs submitted under the previous schema remain readable.
    final['properties']['review'] = obj({**review, 'repeatedQuestions': array(repeated)})
    final['properties']['review']['required'].remove('audienceResponse')  # Absent on earlier completed reports.
    local_time = {'type': ['string', 'null']}
    final['properties']['lessonInfo'] = {'anyOf': [{'type': 'null'}, obj({
        'title': text, 'hostName': text, 'startedAt': local_time, 'endedAt': local_time,
        'participantCount': {'type': 'integer', 'minimum': 0}})]}
    return draft, final


if __name__ == '__main__':
    RESOURCES.mkdir(parents=True, exist_ok=True)
    for name, schema in zip(('report-draft.schema.json', 'report-content.schema.json'), contracts()):
        (RESOURCES / name).write_text(json.dumps(schema, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
