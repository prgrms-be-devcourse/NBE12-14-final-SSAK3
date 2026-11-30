import React, {
    useEffect,
    useId,
    useState,
} from 'react'

import { understandingApi } from '../poll/understandingApi.js'

import {
    barSegments,
    formatRatio,
    roundLabel,
    roundTime,
    statusLabels,
    statusOrder,
} from '../poll/understandingRounds.js'

import './understandingReportChart.css'

const TOP = 28
const LEFT = 48
const RIGHT = 20
const PLOT_HEIGHT = 200
const HEIGHT = TOP + PLOT_HEIGHT + 56
const MAX_BAR_WIDTH = 56

export function UnderstandingReportChart({ roomId }) {
    const [state, setState] = useState({
        loading: true,
        data: null,
        error: '',
    })

    const [attempt, setAttempt] = useState(0)

    const headingId = useId()

    useEffect(() => {
        let active = true

        setState({
            loading: true,
            data: null,
            error: '',
        })

        async function load() {
            if (!active) return

            try {
                const result = await understandingApi(roomId).rounds()

                if (!active) return

                if (
                    String(result?.roomId) !== String(roomId) ||
                    !Array.isArray(result?.rounds)
                ) {
                    throw new Error('INVALID_ROUNDS_RESPONSE')
                }

                setState({
                    loading: false,
                    data: result,
                    error: '',
                })
            } catch (error) {
                if (!active) return

                let message = '이해도 결과를 불러오지 못했습니다.'

                if (error.status === 401) {
                    message = '로그인 상태를 확인해 주세요.'
                } else if (error.status === 403) {
                    message = '이해도 결과를 볼 권한이 없습니다.'
                }

                setState({
                    loading: false,
                    data: null,
                    error: message,
                })
            }
        }

        queueMicrotask(load)

        return () => {
            active = false
        }
    }, [roomId, attempt])

    const rounds = state.data?.rounds ?? []

    return (
        <section
            className="report-understanding-chart"
            aria-labelledby={headingId}
            aria-busy={state.loading}
        >
            <header className="report-uc-heading">
                <h2 id={headingId}>
                    이해도 변화
                </h2>

                {!state.loading && !state.error && (
                    <span>
            마감된 {rounds.length}개 회차
          </span>
                )}
            </header>

            {state.loading ? (
                <p
                    className="report-uc-note"
                    role="status"
                >
                    이해도 결과를 불러오고 있습니다.
                </p>
            ) : state.error ? (
                <div
                    className="report-uc-error"
                    role="alert"
                >
                    <p>{state.error}</p>

                    <button
                        type="button"
                        onClick={() =>
                            setAttempt(count => count + 1)
                        }
                    >
                        다시 시도
                    </button>
                </div>
            ) : rounds.length === 0 ? (
                <p className="report-uc-empty">
                    마감된 이해도 체크가 없습니다.
                </p>
            ) : (
                <RoundsChart data={state.data} />
            )}
        </section>
    )
}

function RoundsChart({ data }) {
    const {
        rounds,
        ratio,
        minCount,
    } = data

    // 회차가 많으면 그래프 너비를 늘려
    // 막대와 회차 번호가 겹치지 않게 한다.
    const width = Math.max(
        560,
        LEFT + RIGHT + rounds.length * 84,
    )

    const plotRight = width - RIGHT

    const slot = (
        plotRight - LEFT
    ) / rounds.length

    const barWidth = Math.min(
        MAX_BAR_WIDTH,
        slot * 0.56,
    )

    const hasThreshold =
        Number.isFinite(ratio) &&
        ratio > 0 &&
        ratio <= 100

    const thresholdY =
        TOP + PLOT_HEIGHT * ratio / 100

    return (
        <>
            <p className="report-uc-note">
                각 회차의 응답자를 100%로 본 이해도 변화입니다.
                미응답자는 이해도 비율에 포함하지 않습니다.
            </p>

            <div
                className="report-uc-scroll"
                tabIndex={0}
                aria-label="회차별 이해도 그래프"
            >
                <svg
                    className="report-uc-svg"
                    viewBox={`0 0 ${width} ${HEIGHT}`}
                    style={{ minWidth: width }}
                    role="img"
                    aria-label={
                        `마감된 ${rounds.length}개 회차의 이해도 변화 그래프`
                    }
                >
                    {/* 가로 기준선 */}
                    <g className="report-uc-grid">
                        {[0, 0.5, 1].map(step => (
                            <line
                                key={step}
                                x1={LEFT}
                                x2={plotRight}
                                y1={TOP + PLOT_HEIGHT * step}
                                y2={TOP + PLOT_HEIGHT * step}
                            />
                        ))}
                    </g>

                    {/* 세로축 비율 */}
                    <g
                        className="report-uc-axis"
                        textAnchor="end"
                    >
                        {[
                            ['100%', 0],
                            ['50%', 0.5],
                            ['0%', 1],
                        ].map(([label, step]) => (
                            <text
                                key={label}
                                x={LEFT - 8}
                                y={
                                    TOP + PLOT_HEIGHT * step + 4
                                }
                            >
                                {label}
                            </text>
                        ))}
                    </g>

                    {/* 회차별 누적 막대 */}
                    {rounds.map((round, index) => {
                        const centerX =
                            LEFT + slot * (index + 0.5)

                        const x =
                            centerX - barWidth / 2

                        const hasResponses =
                            round.respondedParticipants > 0

                        let bottom =
                            TOP + PLOT_HEIGHT

                        const segments = barSegments(round)
                            .map(segment => {
                                const height =
                                    PLOT_HEIGHT * segment.width / 100

                                bottom -= height

                                return {
                                    ...segment,
                                    y: bottom,
                                    height,
                                }
                            })

                        return (
                            <g key={round.pollId}>
                                {hasResponses ? (
                                    segments.map(segment => (
                                        <rect
                                            key={segment.status}
                                            className={
                                                `report-uc-${segment.status.toLowerCase()}`
                                            }
                                            x={x}
                                            y={segment.y}
                                            width={barWidth}
                                            height={segment.height}
                                        >
                                            <title>
                                                {statusLabels[segment.status]}
                                                {' '}
                                                {segment.count}명
                                                {' · '}
                                                {formatRatio(segment.value)}
                                            </title>
                                        </rect>
                                    ))
                                ) : (
                                    <>
                                        <rect
                                            className="report-uc-empty-bar"
                                            x={x}
                                            y={TOP}
                                            width={barWidth}
                                            height={PLOT_HEIGHT}
                                            rx={3}
                                        />

                                        <text
                                            className="report-uc-no-response"
                                            x={centerX}
                                            y={TOP + PLOT_HEIGHT / 2}
                                            textAnchor="middle"
                                        >
                                            응답 없음
                                        </text>
                                    </>
                                )}

                                {/* 서버의 이해 부족 판정 */}
                                {round.lowUnderstanding === true && (
                                    <g className="report-uc-flag">
                                        <rect
                                            x={centerX - 28}
                                            y={TOP - 23}
                                            width={56}
                                            height={18}
                                            rx={9}
                                        />

                                        <text
                                            x={centerX}
                                            y={TOP - 10}
                                            textAnchor="middle"
                                        >
                                            이해 부족
                                        </text>
                                    </g>
                                )}

                                {/* 회차 번호 */}
                                <text
                                    className="report-uc-label"
                                    x={centerX}
                                    y={TOP + PLOT_HEIGHT + 22}
                                    textAnchor="middle"
                                >
                                    {roundLabel(index)}
                                </text>

                                {/* 시작 시간 */}
                                <text
                                    className="report-uc-time"
                                    x={centerX}
                                    y={TOP + PLOT_HEIGHT + 39}
                                    textAnchor="middle"
                                >
                                    {roundTime(round)}
                                </text>
                            </g>
                        )
                    })}

                    {/* 이해 부족 기준선 */}
                    {hasThreshold && (
                        <line
                            className="report-uc-threshold"
                            x1={LEFT}
                            x2={plotRight}
                            y1={thresholdY}
                            y2={thresholdY}
                        />
                    )}
                </svg>
            </div>

            {/* 그래프 범례 */}
            <ul className="report-uc-legend">
                {statusOrder.map(status => (
                    <li key={status}>
            <span
                className={
                    `report-uc-swatch ` +
                    `report-uc-${status.toLowerCase()}`
                }
                aria-hidden="true"
            />

                        {statusLabels[status]}
                    </li>
                ))}

                {hasThreshold && (
                    <li>
            <span
                className="report-uc-dash"
                aria-hidden="true"
            />

                        이해 부족 기준 {ratio}%
                    </li>
                )}
            </ul>

            {/* 회차별 상세 결과 테이블 */}
            <div className="report-uc-table">
                <table>
                    <caption>
                        {hasThreshold && Number.isFinite(minCount)
                            ? `헷갈림과 모르겠음이 ${minCount}명 이상이고, 응답자의 ${ratio}% 이상이면 이해 부족으로 표시합니다.`
                            : '회차별 이해도 체크 최종 집계 결과입니다.'}
                    </caption>

                    <thead>
                    <tr>
                        <th scope="col">회차</th>
                        <th scope="col">응답</th>
                        <th scope="col">이해됨</th>
                        <th scope="col">헷갈림</th>
                        <th scope="col">모르겠음</th>
                        <th scope="col">미응답</th>
                        <th scope="col">부족 비율</th>
                        <th scope="col">표시</th>
                    </tr>
                    </thead>

                    <tbody>
                    {rounds.map((round, index) => (
                        <tr key={round.pollId}>
                            <th scope="row">
                                {roundLabel(index)}

                                <time dateTime={round.openedAt}>
                                    {roundTime(round)}
                                </time>
                            </th>

                            <td>
                                {round.respondedParticipants}
                                /
                                {round.totalParticipants}명
                            </td>

                            <td>
                                {round.counts.UNDERSTOOD}
                            </td>

                            <td>
                                {round.counts.CONFUSED}
                            </td>

                            <td>
                                {round.counts.NOT_UNDERSTOOD}
                            </td>

                            <td>
                                {Math.max(
                                    0,
                                    round.totalParticipants -
                                    round.respondedParticipants,
                                )}
                            </td>

                            <td>
                                {round.respondedParticipants > 0
                                    ? formatRatio(round.lackRatio)
                                    : '—'}
                            </td>

                            <td>
                                {round.lowUnderstanding === true
                                    ? (
                                        <span className="report-uc-badge">
                        이해 부족
                      </span>
                                    )
                                    : '—'}
                            </td>
                        </tr>
                    ))}
                    </tbody>
                </table>
            </div>

            <p className="report-uc-note">
                이해도 체크는 해당 시점에 관찰된 청중의
                응답이며, 강연의 품질을 확정적으로
                평가하는 지표는 아닙니다.
            </p>
        </>
    )
}
