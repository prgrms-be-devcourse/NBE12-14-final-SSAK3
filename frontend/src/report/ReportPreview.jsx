import React, { useMemo, useState } from 'react'
import { lessonRoom } from './lessonPreview.js'
import { ReportPage } from './ReportPage.jsx'
import { createPreviewSource, previewOptions, sampleRoom } from './preview.js'

function Preview({ kind, previewControls }) {
  const source = useMemo(() => createPreviewSource(kind), [kind])
  return <ReportPage source={source} room={kind === 'lesson' ? lessonRoom : sampleRoom} previewControls={previewControls}/>
}
export function ReportPreview() {
  const [kind, setKind] = useState('lesson')
  const scenario = <label className="review-scenarios">시나리오<select value={kind} onChange={event => setKind(event.target.value)}>
    {Object.entries(previewOptions).map(([value, label]) => <option value={value} key={value}>{label}</option>)}
  </select></label>
  return <div className="report-app">
    {kind !== 'lesson' && <aside className="report-preview-bar" aria-label="샘플 미리보기 설정">
      <div><strong>샘플 데이터 미리보기</strong><p>발언·질문·투표는 가상 데이터입니다. 실제 생성 요청이나 LLM 호출은 없습니다.</p></div>
      {scenario}
    </aside>}
    <Preview key={kind} kind={kind} previewControls={kind === 'lesson' ? scenario : null}/>
  </div>
}
