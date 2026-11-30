import React, { useEffect, useState } from 'react'
import { Link, useLocation, useNavigate } from 'react-router-dom'
import { HostProfile } from './HostProfile.jsx'
import { ProfileAvatar } from './ProfileAvatar.jsx'
import { HomeRoomLists } from '../room/HomeRoomLists.jsx'
import { Icon } from '../ui/Icon.jsx'
import { request } from '../stt/api.js'
import { profileRequest, handleProfileSessionError } from './session.js'
import './mypage.css'

const pages = {
    dashboard: {
        title: '마이페이지 대시보드',
        description: '나의 강연 활동과 최근 기록을 확인하세요.',
    },
    rooms: {
        title: '강연 관리',
        description: '준비 중인 강연과 종료된 기록을 관리하세요.',
    },
    account: {
        title: '계정 설정',
        description: '프로필 정보와 계정을 관리하세요.',
    },
}

const reportLabels = {
    COMPLETED: '보고서 완료',
    PENDING: '생성 대기',
    PROCESSING: '보고서 생성 중',
    FAILED: '보고서 생성 실패',
}

const dateFormat = new Intl.DateTimeFormat('ko-KR', {
    timeZone: 'Asia/Seoul',
    year: 'numeric',
    month: 'long',
    day: 'numeric',
})

function StatCard({ icon, label, value, description }) {
    return (
        <article className="mp-stat">
            <span className="mp-stat-icon">
                <Icon name={icon} size={22} />
            </span>

            <h3>{label}</h3>
            <strong>{value}</strong>
            <p>{description}</p>
        </article>
    )
}

function Dashboard({ userId }) {
    const [data, setData] = useState(null)
    const [error, setError] = useState(false)
    const [attempt, setAttempt] = useState(0)

    useEffect(() => {
        let active = true

        async function load() {
            if (!active) return

            try {
                const [home, history] = await Promise.all([
                    request('/rooms/home?readyLimit=3'),
                    request('/rooms/history'),
                ])

                const me = await profileRequest(userId, '/auth/me')

                if (!active) return

                if (String(me.userId) !== String(userId)) {
                    window.location.reload()
                    return
                }

                if (
                    !Array.isArray(home?.liveRooms) ||
                    !Array.isArray(home?.readyRooms?.rooms) ||
                    !Array.isArray(history?.rooms) ||
                    !Number.isInteger(history?.totalCount)
                ) {
                    throw new Error('INVALID_DASHBOARD_RESPONSE')
                }

                setData({ home, history })
                setError(false)
            } catch (e) {
                if (!active) return

                setData(null)

                if (!(await handleProfileSessionError(e, userId))) {
                    if (active) setError(true)
                }
            }
        }

        queueMicrotask(load)

        return () => {
            active = false
        }
    }, [userId, attempt])

    if (error) {
        return (
            <div className="room-card mp-empty">
                <p role="alert">
                    강연 활동을 불러오지 못했습니다.
                </p>

                <button
                    type="button"
                    className="room-secondary"
                    onClick={() => {
                        setError(false)
                        setAttempt(value => value + 1)
                    }}
                >
                    다시 불러오기
                </button>
            </div>
        )
    }

    if (!data) {
        return (
            <p role="status">
                강연 활동을 불러오고 있습니다.
            </p>
        )
    }

    const { home, history } = data
    const readyRooms = home.readyRooms
    const recentRooms = history.rooms.slice(0, 3)

    const completedReports = history.rooms.filter(
        room => room.reportStatus === 'COMPLETED',
    ).length

    const readyCount = readyRooms.nextCursor
        ? `${readyRooms.rooms.length}개 이상`
        : `${readyRooms.rooms.length}개`

    return (
        <div className="mp-dashboard">
            <section aria-labelledby="mp-activity-title">
                <div className="mp-section-heading">
                    <div>
                        <h2 id="mp-activity-title">
                            나의 강연 활동
                        </h2>

                        <p>
                            지금까지의 강연 활동을 확인하세요.
                        </p>
                    </div>
                </div>

                <div className="mp-stats">
                    <StatCard
                        icon="history"
                        label="완료한 강연"
                        value={`${history.totalCount}회`}
                        description="전체 종료된 강연"
                    />

                    <StatCard
                        icon="radio"
                        label="진행 중인 강연"
                        value={`${home.liveRooms.length}개`}
                        description="현재 진행 중인 강연방"
                    />

                    <StatCard
                        icon="calendar"
                        label="준비 중인 강연"
                        value={readyCount}
                        description="시작을 기다리는 강연"
                    />

                    <StatCard
                        icon="file"
                        label="최근 완료 보고서"
                        value={`${completedReports}개`}
                        description={`최근 강연 ${history.rooms.length}개 기준`}
                    />
                </div>
            </section>

            <section className="room-card mp-recent">
                <div className="mp-section-heading">
                    <div>
                        <h2>최근 강연 기록</h2>
                        <p>최근 종료된 강연을 돌아보세요.</p>
                    </div>

                    <Link
                        to="/host/rooms/history"
                        className="mp-link"
                    >
                        전체 기록 보기
                        <Icon name="arrow-right" size={16} />
                    </Link>
                </div>

                {recentRooms.length === 0 ? (
                    <div className="mp-empty">
                        <Icon name="history" size={32} />
                        <strong>아직 종료된 강연이 없습니다.</strong>
                        <p>
                            강연을 완료하면 이곳에서 확인할 수 있습니다.
                        </p>
                    </div>
                ) : (
                    <ul className="mp-recent-list">
                        {recentRooms.map(room => {
                            const path = `/host/rooms/${room.roomId}`

                            return (
                                <li key={room.roomId}>
                                    <div className="mp-recent-info">
                                        <strong>{room.title}</strong>

                                        <span>
                                            {room.endedAt
                                                ? dateFormat.format(
                                                    new Date(room.endedAt),
                                                )
                                                : '종료 일시 미기록'}
                                        </span>
                                    </div>

                                    <div className="mp-recent-actions">
                                        <span className={
                                            room.reportStatus === 'COMPLETED'
                                                ? 'mp-report-status is-completed'
                                                : 'mp-report-status'
                                        }>
                                            {room.reportUnconfirmed
                                                ? '보고서 결과 확인 중'
                                                : reportLabels[room.reportStatus]
                                                || '보고서 미접수'}
                                        </span>

                                        <Link
                                            className="mp-link"
                                            to={
                                                room.reportStatus === 'COMPLETED'
                                                    ? `${path}/report`
                                                    : path
                                            }
                                        >
                                            {room.reportStatus === 'COMPLETED'
                                                ? '보고서 보기'
                                                : '강연 기록 보기'}

                                            <Icon
                                                name="chevron-right"
                                                size={16}
                                            />
                                        </Link>
                                    </div>
                                </li>
                            )
                        })}
                    </ul>
                )}
            </section>
        </div>
    )
}

function LectureManagement() {
    return (
        <div className="mp-management">
            <div className="mp-section-heading">
                <div>
                    <h2>나의 강연 관리</h2>
                    <p>준비 중인 강연과 종료된 기록을 관리하세요.</p>
                </div>

                <Link
                    className="mp-primary-link"
                    to="/host/rooms/new"
                >
                    <Icon name="plus" size={18} />
                    새 강연방
                </Link>
            </div>

            <HomeRoomLists readyOnly />

            <Link
                to="/host/rooms/history"
                className="room-card mp-history-link"
            >
                <span className="mp-stat-icon">
                    <Icon name="history" size={24} />
                </span>

                <div>
                    <strong>종료된 강연 기록</strong>
                    <p>회고 보고서 조회 및 PDF 다운로드</p>
                </div>

                <Icon name="arrow-right" size={20} />
            </Link>
        </div>
    )
}

export function HostMyPage({ user, setUser, onBack }) {
    const location = useLocation()
    const navigate = useNavigate()

    const requested = new URLSearchParams(
        location.search,
    ).get('tab')

    const tab = Object.hasOwn(pages, requested)
        ? requested
        : 'dashboard'

    const page = pages[tab]

    return (
        <section
            className="host-mypage"
            aria-labelledby="mypage-title"
        >
            <header className="mp-heading">
                <div>
                    <h1 id="mypage-title" tabIndex={-1}>
                        {page.title}
                    </h1>

                    <p>{page.description}</p>
                </div>

                <button
                    type="button"
                    className="room-secondary"
                    onClick={onBack}
                >
                    돌아가기
                </button>
            </header>

            {tab === 'dashboard' && (
                <>
                    <div className="mp-profile-card">
                        <ProfileAvatar
                            user={user}
                            className="mp-avatar"
                        />

                        <div className="mp-profile-info">
                            <span>RE:ACT 강연자</span>
                            <h2>{user.name}</h2>
                            <p>{user.email}</p>
                        </div>

                        <button
                            type="button"
                            className="mp-profile-edit"
                            onClick={() => navigate(
                                '/host/profile?tab=account',
                                {
                                    replace: true,
                                    state: location.state,
                                },
                            )}
                        >
                            프로필 수정
                        </button>
                    </div>

                    <Dashboard userId={user.userId} />
                </>
            )}

            {tab === 'rooms' && (
                <LectureManagement />
            )}

            {tab === 'account' && (
                <HostProfile
                    user={user}
                    setUser={setUser}
                    onBack={onBack}
                    embedded
                />
            )}
        </section>
    )
}
