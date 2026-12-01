import { useLocation, useNavigate } from 'react-router-dom'

const paths = {
  home: '/host/rooms',
  new: '/host/rooms/new',
  history: '/host/rooms/history',
  profile: '/host/profile',
  'profile-rooms': '/host/profile?tab=rooms',
  'profile-account': '/host/profile?tab=account',
}

export function useHostNavigation() {
  const navigate = useNavigate()
  const route = useLocation()

  return function goToSection(section) {
    const target = paths[section]
    if (!target) return

    const samePage = route.pathname + route.search === target
    if (samePage && section !== 'history') return

    const isProfile = target.startsWith('/host/profile')
    const alreadyProfile = route.pathname === '/host/profile'
    navigate(target, {
      replace: samePage || (isProfile && alreadyProfile),
      state: isProfile ? (alreadyProfile ? route.state : { fromWorkspace: true }) : { section },
    })
  }
}
