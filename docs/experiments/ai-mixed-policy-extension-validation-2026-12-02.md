# AI MIXED 정책 확장 평가: 3회 반복 검증

## 목적과 범위

- 확장 fixture 7개를 `gemini-3.5-flash-lite`로 시나리오당 1회씩, 총 3회 평가했다.
- 기존 8개 fixture와 기존 품질 보고서는 실행·수정하지 않았다.
- 확인 필요 정답은 사람이 `QUESTION` 또는 `REQUEST`로 라벨링한 원본 메시지다. 선택 category는 `QUESTION`, `REQUEST`, `MIXED`다.
- category 기대값은 사람 기대 그룹과 실제 `sourceMessageIds` 구성이 정확히 일치할 때만 비교한다. `MISSING`, `PARTIAL`, `SPLIT`, `MERGED`는 category 위반과 별도로 기록한다.

## 원본 보고서

1. `build/reports/ai-quality/mixed-category-policy/extension/20261202-001350/`
2. `build/reports/ai-quality/mixed-category-policy/extension/20261202-001825/`
3. `build/reports/ai-quality/mixed-category-policy/extension/20261202-001955/`

## 전체 결과

| 항목 | 1회차 | 2회차 | 3회차 | 3회 합계/판정 |
|---|---:|---:|---:|---|
| 성공한 scenario-run | 7/7 | 7/7 | 7/7 | 21/21 |
| 질문·요청 Recall | 1.000 | 1.000 | 1.000 | 45/45 원본 메시지 포착 |
| 확인 필요 그룹 Precision | 1.000 | 1.000 | 0.889 | 23/24 선택 그룹 적중, 0.958 |
| MIXED 정책 위반 | 0 | 0 | 1 | 1 |
| MISSING | 0 | 0 | 0 | 0 |
| PARTIAL | 0 | 0 | 0 | 0 |
| SPLIT | 2 | 2 | 2 | 6개 scenario-run, 4개 scenario |
| MERGED | 0 | 0 | 0 | 0 |
| 정확히 구성된 그룹의 기대 category 위반 | 0 | 0 | 0 | 0 |

`opinion-confusion-main-opinion`은 확인 필요 정답 메시지가 없으므로 Recall은 N/A다. 3회차의 Precision 0.889는 이 scenario의 CONFUSION 메시지 하나가 `QUESTION`으로 분류되어 확인 필요 그룹으로 잘못 선택된 결과를 포함한다.

## 시나리오별 일관성

| 시나리오 | 1회차 | 2회차 | 3회차 | 판정 |
|---|---|---|---|---|
| `mixed-cache-question-request` | QUESTION+REQUEST로 SPLIT | MIXED 단일 그룹 | MIXED 단일 그룹 | 1/3 SPLIT. 질문·요청 포착은 안정적이나 MIXED 단일 그룹화는 변동 |
| `mixed-logging-request-opinion` | MIXED 단일 그룹 | MIXED+OPINION으로 SPLIT | MIXED 단일 그룹 | 1/3 SPLIT. 요청·의견을 함께 묶는 정도가 변동 |
| `mixed-transaction-question-confusion` | MIXED 단일 그룹 | MIXED 단일 그룹 | QUESTION+CONFUSION+QUESTION으로 SPLIT | 1/3 SPLIT. 확인 필요 메시지 포착은 유지 |
| `opinion-confusion-main-opinion` | OPINION+CONFUSION으로 SPLIT | OPINION+CONFUSION으로 SPLIT | OPINION+QUESTION으로 SPLIT | 3/3 SPLIT. 주제 수준 병합 기대와 모델의 발화 의도 분리가 일관되게 다름 |
| `request-only-reexplain` | REQUEST | REQUEST | REQUEST | 안정 |
| `question-only-authentication` | QUESTION | QUESTION | QUESTION | 안정 |
| `separate-question-and-request-topics` | QUESTION / REQUEST 분리 | QUESTION / REQUEST 분리 | QUESTION / REQUEST 분리 | 안정 |

## 반복된 그룹 구성 불일치

`SPLIT`은 총 6개 scenario-run에서 발생했으며, 서로 다른 scenario는 4개다.

- `opinion-confusion-main-opinion`: 3/3회 반복
  - OPINION 메시지(2401, 2403)와 이해 부족 메시지(2402)를 모델이 별도 topic으로 분리했다.
  - fixture는 하나의 상위 논의로 묶는 것을 기대했지만, 현재 프롬프트는 발화 유형이 다른 이유만으로 분리하지 말라고 하면서도 실제 논의 목적이 다르면 분리하라고 한다. 모델은 “이벤트 기반 도입 의견”과 “중복 처리 방법 이해 부족”을 별도 목적이라고 해석한 것으로 보인다.
- `mixed-cache-question-request`: 1/3회
  - 질문(2101, 2103)과 코드 예시 요청(2102)을 분리했다.
- `mixed-logging-request-opinion`: 1/3회
  - 요청 ID 시연 요청이 포함된 MIXED 그룹과 로그 필드 가독성 우려 의견을 분리했다.
- `mixed-transaction-question-confusion`: 1/3회
  - 전파 옵션 질문, 이해 부족, 적용 질문을 세 topic으로 분리했다.

누락·부분 포함·서로 다른 기대 그룹의 병합은 관측되지 않았다. 따라서 이번 표본에서는 내용 손실보다, 같은 상위 주제를 하나의 MIXED 그룹으로 유지하는 일관성이 더 큰 변동 요인이다.

## `opinion-confusion-main-opinion`의 CONFUSION → QUESTION 분류

3회차에서 메시지 2402는 다음과 같이 단독 `QUESTION`으로 분류됐다.

> 이벤트가 여러 번 전달될 때 중복 처리를 어떻게 막는지는 아직 잘 모르겠어요.

사람 라벨은 명시적인 답변·행동 요구보다 이해 부족 표현이 중심이라고 판단해 `CONFUSION`으로 두었다. 반면 문장 내부의 “어떻게 막는지”는 정보 탐색 질문으로도 해석될 수 있다. 모델은 이 질문형 의미를 우선해 `QUESTION`으로 분류한 것으로 보인다.

영향은 다음과 같다.

- 이번 평가기의 확인 필요 정책에서 `QUESTION`은 선택 대상이므로, 실제 요청·질문이 아닌 이해 부족 표현이 확인 필요 항목으로 1건 추가된다.
- 이 때문에 3회차 확인 필요 그룹 Precision은 0.889, 전체 3회 결합 Precision은 0.958이 됐다.
- 이는 MIXED 위반이라기보다 `CONFUSION`과 QUESTION의 경계 해석 불일치다. 해당 메시지가 별도 topic으로 분리됐기 때문에 category 기대값 위반에는 포함되지 않고, label 기반 MIXED 정책 위반으로만 기록됐다.

## 개선 판단

### 프롬프트 또는 평가 기준 개선을 검토할 항목

1. **CONFUSION과 QUESTION의 경계 예시 보강**
   - “어떻게/무엇인지”를 포함해도 “아직 모르겠다·헷갈린다”가 발화의 중심이고 강연자에게 직접 답을 요구하지 않으면 CONFUSION이라는 대조 예시를 프롬프트에 추가하는 방안을 검토할 수 있다.
   - 다만 실제 강연자에게는 이런 이해 부족 표현도 대응 가치가 있으므로, 확인 필요 목록이 QUESTION/REQUEST/MIXED로 확장될 예정이라면 UX상 영향은 제한적일 수 있다.

2. **상위 주제 병합 기준 명확화**
   - 동일 기술 주제의 의견·질문·요청·혼란을 하나의 MIXED로 묶는 것을 더 강하게 요구하면 cache/logging/transaction scenario의 일시적 SPLIT을 줄일 가능성이 있다.
   - 반대로 `opinion-confusion-main-opinion`처럼 실제 논의 목적이 다른 메시지를 과도하게 합칠 위험이 있어, 단순히 “항상 하나로 묶기”는 적절하지 않다.

### 현재 결과만으로 판단하기 어려운 항목

- 3회·7개 합성 scenario만으로 프롬프트 수정 효과나 실강연 일반화 성능을 확정할 수 없다.
- 각 scenario는 1회씩만 호출됐으므로 모델 버전·서비스 부하·시간대에 따른 변동을 분리할 수 없다.
- 요약의 사실성·누락·왜곡은 이 평가의 자동 지표가 아니라 사람 검토가 필요하다.
- `opinion-confusion-main-opinion`의 분리는 모델 오류일 수도 있지만, fixture의 “한 그룹” 기대가 실제 사용자 경험에 맞는지 재검토해야 한다.

## 결론

- 질문·요청 메시지 포착은 3회 모두 1.000으로 안정적이었다.
- MIXED 정책 위반은 21개 scenario-run 중 1건이며, 원인은 CONFUSION/QUESTION 경계의 해석 차이다.
- 결과 누락·부분 구성·잘못된 주제 병합은 관측되지 않았다.
- 다만 상위 주제를 하나의 MIXED로 묶는 동작은 일부 변동이 있었고, 특히 `opinion-confusion-main-opinion`의 분리는 3회 모두 재현됐다.
- 현 시점에는 운영 프롬프트를 즉시 변경하기보다, CONFUSION-QUESTION 경계와 상위 주제 병합 기대에 대한 사람 검토 데이터를 추가한 뒤 제한된 재평가로 효과를 확인하는 것이 적절하다.
