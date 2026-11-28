import React, { lazy, Suspense, useState } from "react";
import { Sidebar } from "./sidebar.jsx";
import { Login } from "./Login.jsx";
import { useApp } from "./store.jsx";

const PAGES = {
  home: lazy(() => import("./pages/Home.jsx").then(({ HomePage }) => ({ default: HomePage }))),
  notices: lazy(() => import("./pages/Notices.jsx").then(({ NoticesPage }) => ({ default: NoticesPage }))),
  lms: lazy(() => import("./pages/Lms.jsx").then(({ LmsPage }) => ({ default: LmsPage }))),
  portal: lazy(() => import("./pages/Portal.jsx").then(({ PortalPage }) => ({ default: PortalPage }))),
  counseling: lazy(() => import("./pages/Counseling.jsx").then(({ CounselingPage }) => ({ default: CounselingPage }))),
  chatbot: lazy(() => import("./pages/Chatbot.jsx").then(({ ChatbotPage }) => ({ default: ChatbotPage }))),
  settings: lazy(() => import("./pages/Settings.jsx").then(({ SettingsPage }) => ({ default: SettingsPage }))),
};

export default function App() {
  const { authed, onAuthed } = useApp();
  const [page, setPage] = useState("home");

  if (!authed) {
    return <Login onAuthed={onAuthed} />;
  }

  const Current = PAGES[page] || PAGES.home;

  return (
    <div className="app-frame">
      <Sidebar page={page} onNav={setPage} />
      <main className="main">
        <Suspense fallback={<p className="page-sub" role="status">불러오는 중…</p>}>
          <Current />
        </Suspense>
      </main>
    </div>
  );
}
