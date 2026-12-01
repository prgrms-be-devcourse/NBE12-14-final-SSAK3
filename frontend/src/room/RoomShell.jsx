import React, { useEffect, useRef, useState } from 'react'
import { useLocation } from 'react-router-dom'
import { Brand } from '../ui/Brand.jsx'
import { Icon } from '../ui/Icon.jsx'
import { ProfileAvatar } from '../profile/ProfileAvatar.jsx'
import './host-layout.css'

function HostMenu({
                    mobile = false,
                    section,
                    canInvite,
                    inviteOpen,
                    navigationDisabled,
                    choose,
                  }) {
  function navigationItem(target, label, icon) {
    return <button
        type="button"
        className="host-menu-item"
        disabled={navigationDisabled}
        aria-current={section === target ? 'location' : undefined}
        onClick={() => choose(target)}
    >
      <Icon name={icon} size={19} />
      {label}
    </button>
  }

  return <nav aria-label="강연자 메뉴" className="host-menu">
    {navigationItem('home', '홈', 'home')}
    {navigationItem('new', '새 강연방', 'plus')}
    {navigationItem('history', '내 강연 기록', 'history')}

    {canInvite && <button
        type="button"
        className="host-menu-item host-invite-action"
        id={mobile ? undefined : 'host-invite-trigger'}
        aria-haspopup="dialog"
        aria-expanded={inviteOpen}
        aria-controls={inviteOpen ? 'host-invite-panel' : undefined}
        onClick={() => choose('invite')}
    >
      <Icon name="qr" size={19} />
      청중 초대
    </button>}
  </nav>
}

function HostAccount({
                       user,
                       logout,
                       logoutDisabled,
                       navigationDisabled,
                       choose,
                       section,
                       mobile = false,
                     }) {
  const [open, setOpen] = useState(false)
  const [position, setPosition] = useState(null)

  const wrapper = useRef(null)
  const trigger = useRef(null)
  const route = useLocation()

  const requested = new URLSearchParams(route.search).get('tab')

  const activeTab = requested === 'rooms' || requested === 'account'
      ? requested
      : 'dashboard'

  const menuId = mobile
      ? 'host-mypage-mobile'
      : 'host-mypage-desktop'

  const items = [
    { target: 'profile', tab: 'dashboard', label: '대시보드', icon: 'chart' },
    { target: 'profile-rooms', tab: 'rooms', label: '강연 관리', icon: 'calendar' },
    { target: 'profile-account', tab: 'account', label: '계정 설정', icon: 'users' },
  ]

  function showMenu() {
    if (navigationDisabled) return

    if (!mobile && trigger.current) {
      const rect = trigger.current.getBoundingClientRect()

      setPosition({
        left: rect.right,
        top: Math.max(
            8,
            Math.min(rect.top, window.innerHeight - 210),
        ),
      })
    }

    setOpen(true)
  }

  useEffect(() => {
    if (!open) return

    function outside(event) {
      if (!wrapper.current?.contains(event.target)) {
        setOpen(false)
      }
    }

    function resize() {
      setOpen(false)
    }

    const rail = wrapper.current?.closest('.host-rail')

    document.addEventListener('pointerdown', outside)
    window.addEventListener('resize', resize)
    rail?.addEventListener('scroll', resize)

    return () => {
      document.removeEventListener('pointerdown', outside)
      window.removeEventListener('resize', resize)
      rail?.removeEventListener('scroll', resize)
    }
  }, [open])

  useEffect(() => {
    setOpen(false)
  }, [route.key, navigationDisabled])

  if (!user) return null

  return <div className="host-rail-account">
    <div
        ref={wrapper}
        className="host-profile-menu-wrap"
        onPointerEnter={event => {
          if (!mobile && event.pointerType === 'mouse') {
            showMenu()
          }
        }}
        onPointerLeave={event => {
          if (!mobile && event.pointerType === 'mouse') {
            if (
                wrapper.current?.contains(document.activeElement) &&
                document.activeElement !== trigger.current
            ) return

            setOpen(false)
          }
        }}
        onBlur={event => {
          if (!event.currentTarget.contains(event.relatedTarget)) {
            setOpen(false)
          }
        }}
        onKeyDown={event => {
          if (event.key === 'Escape' && open) {
            event.preventDefault()
            event.stopPropagation()

            setOpen(false)
            trigger.current?.focus()
          }
        }}
    >
      <button
          ref={trigger}
          type="button"
          className="host-profile-link"
          aria-label={`마이페이지 · ${user.name || '강연자'}`}
          aria-current={section === 'profile' ? 'page' : undefined}
          aria-expanded={open && !navigationDisabled}
          aria-controls={open && !navigationDisabled ? menuId : undefined}
          disabled={navigationDisabled}
          onClick={event => {
            if (open && (mobile || event.detail === 0)) {
              setOpen(false)
            } else {
              showMenu()
            }
          }}
      >
        <ProfileAvatar user={user} className="host-avatar" />

        <span className="host-mypage-label">
          마이페이지
        </span>

        <span className="host-account-name" title={user.name}>
          {user.name}
        </span>
      </button>

      {open && !navigationDisabled && (
          <nav
              id={menuId}
              className="host-profile-dropdown"
              aria-label="마이페이지 메뉴"
              style={mobile ? undefined : position}
          >
            <p className="host-profile-dropdown-title">
              마이페이지
            </p>

            {items.map(item => (
                <button
                    key={item.target}
                    type="button"
                    className="host-profile-option"
                    aria-current={
                      section === 'profile' && activeTab === item.tab
                          ? 'page'
                          : undefined
                    }
                    onClick={() => {
                      setOpen(false)
                      choose(item.target)
                    }}
                >
                  <Icon name={item.icon} size={19} />

                  <span>{item.label}</span>

                  <Icon name="chevron-right" size={15} />
                </button>
            ))}
          </nav>
      )}
    </div>

    <button
        className="host-logout"
        type="button"
        disabled={logoutDisabled}
        onClick={logout}
    >
      <Icon name="log-out" size={19} />
      로그아웃
    </button>
  </div>
}

export function RoomShell({
                            user,
                            logout,
                            logoutDisabled,
                            onNavigate,
                            section,
                            canInvite,
                            inviteOpen,
                            onToggleInvite,
                            navigationDisabled = false,
                            headerStatus,
                            children,
                          }) {
  const drawer = useRef(null)
  const [menuOpen, setMenuOpen] = useState(false)

  useEffect(() => {
    const mobile = window.matchMedia('(max-width: 760px)')

    const resized = () => {
      if (!mobile.matches) drawer.current?.close()
    }

    mobile.addEventListener('change', resized)

    return () => mobile.removeEventListener('change', resized)
  }, [])

  function choose(target) {
    if (drawer.current?.open) drawer.current.close()

    if (target === 'invite') onToggleInvite()
    else onNavigate(target)
  }

  const menuProps = {
    section,
    canInvite,
    inviteOpen,
    navigationDisabled,
    choose,
  }

  const accountProps = {
    user,
    logout,
    logoutDisabled,
    navigationDisabled,
    choose,
    section,
  }

  return <div className="room-app host-shell">
    <a className="host-skip" href="#host-main">
      본문으로 이동
    </a>

    <header className="host-bar">
      <button
          id="host-menu-trigger"
          type="button"
          aria-label="메뉴 열기"
          aria-expanded={menuOpen}
          aria-haspopup="dialog"
          aria-controls="host-mobile-menu"
          className="host-icon-button"
          onClick={() => {
            drawer.current.showModal()
            setMenuOpen(true)
          }}
      >
        <Icon name="menu" />
      </button>

      <button
          type="button"
          className="host-brand"
          aria-label="RE:ACT 홈"
          disabled={navigationDisabled}
          onClick={() => choose('home')}
      >
        <Brand />
      </button>

      <span className="host-context">
        강연자 워크스페이스
      </span>
      {headerStatus}
    </header>

    <aside className="host-rail">
      <HostMenu {...menuProps} />

      <div className="host-rail-bottom">

        <HostAccount {...accountProps} />
      </div>
    </aside>

    <dialog
        id="host-mobile-menu"
        ref={drawer}
        className="host-mobile-menu"
        aria-labelledby="host-menu-heading"
        onClose={() => setMenuOpen(false)}
        onClick={event => {
          if (event.target === event.currentTarget) {
            drawer.current.close()
          }
        }}
    >
      <div className="host-drawer-content">
        <div className="host-drawer-header">
          <h2 id="host-menu-heading">메뉴</h2>

          <button
              type="button"
              aria-label="메뉴 닫기"
              className="host-icon-button"
              onClick={() => drawer.current.close()}
          >
            <Icon name="x" />
          </button>
        </div>

        <HostMenu {...menuProps} mobile />

        <div className="host-drawer-bottom">
          <HostAccount
              {...accountProps}
              key={menuOpen ? 'open' : 'closed'}
              mobile
          />
        </div>
      </div>
    </dialog>

    <div className="host-body">
      <main id="host-main" tabIndex={-1}>
        {children}
      </main>
    </div>
  </div>
}
