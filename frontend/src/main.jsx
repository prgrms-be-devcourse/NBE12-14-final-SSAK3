import React from 'react'
import { createRoot } from 'react-dom/client'
import {
  BrowserRouter,
  Routes,
  Route,
  Navigate,
} from 'react-router-dom'

import { SttDemo } from './stt/SttDemo.jsx'
import { ReportPreview } from './report/ReportPreview.jsx'
import { ReportWorkspace } from './report/ReportPage.jsx'
import { HostReportPage } from './report/HostReportPage.jsx'
import { RoomApp } from './room/RoomApp.jsx'
import { AuthPage } from './auth/AuthPage.jsx'
import { RecoveryPage } from './auth/RecoveryPage.jsx'
import { EntryPage } from './auth/EntryPage.jsx'
import { JoinCodePage } from './auth/JoinCodeForm.jsx'
import { AudienceAnalysisPage } from './ai/AudienceAnalysisPage.jsx'

import {
  AudienceEntryPage,
  ParticipationEndedPage,
} from './audience/AudienceEntryPage.jsx'

import './ui/theme.css'

const LandingPage = React.lazy(() => import('./landing/LandingPage.jsx'))
const publicHome = (
  <React.Suspense fallback={<p role="status">소개 화면을 불러오는 중입니다.</p>}>
    <LandingPage />
  </React.Suspense>
)

const render = () => createRoot(document.getElementById('root')).render(
    <React.StrictMode>
      <BrowserRouter>
        <Routes>

          <Route path="/" element={publicHome} />
          <Route path="/preview/home" element={publicHome} />
          <Route path="/studio" element={<EntryPage />} />

          <Route
              path="/login"
              element={<AuthPage />}
          />

          <Route
              path="/signup"
              element={<AuthPage />}
          />

          <Route path="/social-signup" element={<AuthPage />} />
          <Route path="/find-account" element={<RecoveryPage mode="find" />} />
          <Route path="/forgot-password" element={<RecoveryPage mode="forgot" />} />
          <Route path="/reset-password" element={<RecoveryPage mode="reset" />} />

          <Route
              path="/join"
              element={<JoinCodePage />}
          />

          <Route
              path="/host/rooms"
              element={<RoomApp homePage />}
          />

          <Route
              path="/host/profile"
              element={<RoomApp profilePage />}
          />

          <Route
              path="/host/rooms/history"
              element={<RoomApp historyPage />}
          />

          <Route
              path="/host/rooms/:roomId"
              element={<RoomApp />}
          />

          <Route element={<ReportWorkspace />}>
            <Route path="/host/rooms/:roomId/report" element={<HostReportPage />} />
            <Route path="/preview/reports" element={<ReportPreview />} />
          </Route>

          <Route
              path="/join/:joinCode"
              element={<AudienceEntryPage />}
          />

          <Route
              path="/participation-ended/ended"
              element={<ParticipationEndedPage reason="ended" />}
          />

          <Route
              path="/participation-ended/unavailable"
              element={<ParticipationEndedPage reason="unavailable" />}
          />

          <Route
              path="/dev/stt"
              element={<SttDemo />}
          />

          <Route
              path="/dev/rooms/:roomId/ai"
              element={<AudienceAnalysisPage />}
          />

          <Route
              path="*"
              element={<Navigate to="/" replace />}
          />

        </Routes>
      </BrowserRouter>
    </React.StrictMode>,
)

// 개발 서버에서는 /host/rooms/9999 로 가짜 데이터의 종료된 강연을 볼 수 있다. 운영 빌드에서는 이 분기가 빠진다.
if (import.meta.env.DEV) import('./dev/demoApi.js').then(render, render)
else render()
