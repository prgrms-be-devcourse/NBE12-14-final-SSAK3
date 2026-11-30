import { test, expect } from '@playwright/test'

const roomId = 10
const base = `/api/v1/rooms/${roomId}`

const room = {
    roomId,
    title: '이해도 보고서 테스트 강연',
    status: 'ENDED',
    createdAt: '2026-11-21T00:00:00Z',
    startedAt: '2026-11-21T01:00:00Z',
    endedAt: '2026-11-21T02:00:00Z',
}

const content = {
    overview: {
        mainInterests: [{
            text: '청중은 강연의 핵심 개념에 관심을 보였습니다.',
            evidence: [],
            relatedWindows: [],
            limitations: [],
        }],
        reviewPoints: [],
        suggestions: [],
    },
    timeline: [],
    dataLimitations: [],
}

const rounds = [
    {
        pollId: 1,
        openedAt: '2026-11-21T01:10:00Z',
        closedAt: '2026-11-21T01:11:00Z',
        totalParticipants: 12,
        respondedParticipants: 10,
        counts: {
            UNDERSTOOD: 6,
            CONFUSED: 3,
            NOT_UNDERSTOOD: 1,
        },
        lackCount: 4,
        lackRatio: 40,
        lowUnderstanding: true,
    },
    {
        pollId: 2,
        openedAt: '2026-11-21T01:20:00Z',
        closedAt: '2026-11-21T01:21:00Z',
        totalParticipants: 5,
        respondedParticipants: 0,
        counts: {
            UNDERSTOOD: 0,
            CONFUSED: 0,
            NOT_UNDERSTOOD: 0,
        },
        lackCount: 0,
        lackRatio: 0,
        lowUnderstanding: false,
    },
]

async function setupReport(page, {
    initialRounds = rounds,
    roundsFail = false,
} = {}) {
    const state = {
        rounds: initialRounds,
        roundsFail,
        roundReads: 0,
    }

    await page.route('**/api/v1/**', route => {
        const path = new URL(route.request().url()).pathname

        const ok = data => route.fulfill({
            json: { data },
        })

        if (path === base) {
            return ok(room)
        }

        if (path === `${base}/reports`) {
            return ok({
                roomId,
                status: 'COMPLETED',
                content,
            })
        }

        if (path === `${base}/polls/understanding-rounds`) {
            state.roundReads++

            if (state.roundsFail) {
                return route.fulfill({
                    status: 500,
                    json: { code: 'INTERNAL_ERROR' },
                })
            }

            return ok({
                roomId,
                ratio: 40,
                minCount: 3,
                rounds: state.rounds,
            })
        }

        return route.fulfill({
            status: 404,
            json: { code: 'NOT_FOUND' },
        })
    })

    return state
}

const reportChart = page => page.getByRole('region', {
    name: '이해도 변화',
    exact: true,
})

async function openReport(page) {
    await page.goto(`/host/rooms/${roomId}/report`)

    await expect(page.getByText('보고서 완료', {
        exact: true,
    })).toBeVisible()

    await expect(page.getByRole('heading', {
        name: '강연을 돌아보는 세 가지 관점',
    })).toBeVisible()
}

test('종료 보고서에 회차별 이해도 그래프와 최종 집계 결과를 표시한다', async ({ page }) => {
    await setupReport(page)
    await openReport(page)

    const chart = reportChart(page)

    await expect(chart).toBeVisible()
    await expect(chart.getByText('마감된 2개 회차')).toBeVisible()

    // 기존 보고서 본문이 유지되는지 확인한다.
    await expect(page.getByText(
        '청중은 강연의 핵심 개념에 관심을 보였습니다.',
    )).toBeVisible()

    const svg = chart.getByRole('img')

    await expect(svg).toBeVisible()

    // 응답이 있는 회차에는 세 가지 누적 막대를 표시한다.
    const understood = svg.locator('rect.report-uc-understood')
    const confused = svg.locator('rect.report-uc-confused')
    const notUnderstood = svg.locator('rect.report-uc-not_understood')

    await expect(understood).toHaveCount(1)
    await expect(confused).toHaveCount(1)
    await expect(notUnderstood).toHaveCount(1)

    const heights = await Promise.all(
        [understood, confused, notUnderstood].map(async bar =>
            Number(await bar.getAttribute('height')),
        ),
    )

    const totalHeight = heights.reduce((sum, height) => sum + height, 0)

    // 미응답자 2명을 제외한 응답자 10명 기준이다.
    expect(heights[0] / totalHeight * 100).toBeCloseTo(60)
    expect(heights[1] / totalHeight * 100).toBeCloseTo(30)
    expect(heights[2] / totalHeight * 100).toBeCloseTo(10)

    // 응답자가 없는 회차는 빈 막대로 표시한다.
    await expect(svg.locator('.report-uc-empty-bar')).toHaveCount(1)
    await expect(svg.locator('.report-uc-no-response')).toHaveText('응답 없음')

    // 서버에서 제공한 이해 부족 기준을 사용한다.
    const threshold = svg.locator('.report-uc-threshold')

    await expect(threshold).toHaveCount(1)

    const gridLines = svg.locator('.report-uc-grid line')
    const top = Number(await gridLines.first().getAttribute('y1'))
    const bottom = Number(await gridLines.last().getAttribute('y1'))
    const thresholdY = Number(await threshold.getAttribute('y1'))

    expect((thresholdY - top) / (bottom - top) * 100).toBeCloseTo(40)

    await expect(svg.locator('.report-uc-flag')).toHaveCount(1)

    // 회차별 상세 테이블의 집계 결과를 검증한다.
    const table = chart.getByRole('table')
    const rows = table.locator('tbody tr')

    await expect(rows).toHaveCount(2)

    const first = rows.nth(0)
    const second = rows.nth(1)

    await expect(first.getByRole('rowheader')).toContainText('1회차')
    await expect(first.getByRole('rowheader')).toContainText('10:10')

    await expect(first.getByRole('cell')).toHaveText([
        /10\s*\/\s*12명/,
        '6',
        '3',
        '1',
        '2',
        '40.0%',
        '이해 부족',
    ])

    await expect(second.getByRole('rowheader')).toContainText('2회차')

    await expect(second.getByRole('cell')).toHaveText([
        /0\s*\/\s*5명/,
        '0',
        '0',
        '0',
        '5',
        '—',
        '—',
    ])

    // 이해도 그래프는 AI 요약 다음, 상세 기록 이전에 위치한다.
    const placedCorrectly = await page.evaluate(() => {
        const overview = document.getElementById('report-overview-title')
        const graph = document.getElementById('report-understanding-section')
        const timeline = document.getElementById('report-timeline-title')

        return Boolean(
            overview && graph && timeline &&
            (overview.compareDocumentPosition(graph) &
                Node.DOCUMENT_POSITION_FOLLOWING) &&
            (graph.compareDocumentPosition(timeline) &
                Node.DOCUMENT_POSITION_FOLLOWING),
        )
    })

    expect(placedCorrectly).toBe(true)

    // 보고서 목차를 통해 이해도 영역으로 이동한다.
    await page.getByRole('navigation', {
        name: '보고서 목차',
    }).getByRole('link', {
        name: '이해도 변화',
        exact: true,
    }).click()

    await expect(page).toHaveURL(/#report-understanding-section$/)

    // 모바일에서는 그래프 내부만 스크롤되고 페이지가 넘치지 않는다.
    await page.setViewportSize({ width: 390, height: 844 })

    await expect(chart).toBeVisible()

    expect(await page.evaluate(() =>
        document.documentElement.scrollWidth <= innerWidth,
    )).toBe(true)
})

test('마감된 이해도 체크가 없으면 빈 상태를 표시한다', async ({ page }) => {
    await setupReport(page, { initialRounds: [] })
    await openReport(page)

    const chart = reportChart(page)

    await expect(chart.getByText('마감된 0개 회차')).toBeVisible()

    await expect(chart.getByText(
        '마감된 이해도 체크가 없습니다.',
        { exact: true },
    )).toBeVisible()

    await expect(chart.getByRole('img')).toHaveCount(0)
    await expect(chart.getByRole('table')).toHaveCount(0)

    await expect(page.getByRole('heading', {
        name: '시간대별 상세 기록',
    })).toBeVisible()
})

test('이해도 조회에 실패해도 기존 보고서를 유지하고 재시도할 수 있다', async ({ page }) => {
    const state = await setupReport(page, {
        roundsFail: true,
    })

    await openReport(page)

    const chart = reportChart(page)

    await expect(chart.getByRole('alert')).toContainText(
        '이해도 결과를 불러오지 못했습니다.',
    )

    // 그래프 API 실패가 기존 보고서에 영향을 주지 않는다.
    await expect(page.getByText(
        '청중은 강연의 핵심 개념에 관심을 보였습니다.',
    )).toBeVisible()

    await expect(page.getByRole('heading', {
        name: '시간대별 상세 기록',
    })).toBeVisible()

    expect(state.roundReads).toBe(1)

    // 서버가 복구된 후 명시적으로 다시 조회한다.
    state.roundsFail = false

    await chart.getByRole('button', {
        name: '다시 시도',
        exact: true,
    }).click()

    await expect(chart.getByRole('alert')).toHaveCount(0)
    await expect(chart.getByRole('img')).toBeVisible()
    await expect(chart.getByRole('table')).toBeVisible()

    expect(state.roundReads).toBe(2)
})
