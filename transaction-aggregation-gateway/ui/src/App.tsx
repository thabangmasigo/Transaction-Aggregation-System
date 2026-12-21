import { useEffect, useState } from 'react';
import { Link, NavLink, Navigate, Route, Routes } from 'react-router';
import { api } from './api';
import { FileDetailPage } from './pages/FileDetailPage';
import { FilesPage } from './pages/FilesPage';
import { UploadPage } from './pages/UploadPage';
import type { Me } from './types';

export function App() {
  const [me, setMe] = useState<Me>();
  const [signingOut, setSigningOut] = useState(false);

  // Sent with the CSRF header like any other change; then on to Keycloak to end its session too, and back.
  const signOut = () => {
    setSigningOut(true);
    api.signOut().then(
      ({ location }) => window.location.assign(location),
      () => {
        setSigningOut(false);
        window.alert("Couldn't sign out. Please try again.");
      },
    );
  };

  useEffect(() => {
    // The page itself needs a session, so this normally just succeeds; a 401 sends the user to the login.
    api.me().then(setMe, () => undefined);
  }, []);

  return (
    <div className="app">
      <header className="topbar">
        <div className="topbar-inner">
          <Link to="/files" className="brand">
            <img src="/favicon.svg" alt="" width={26} height={26} />
            <span>Transaction Files</span>
          </Link>
          <nav className="nav">
            <NavLink to="/files" end>
              Files
            </NavLink>
            <NavLink to="/upload">Upload</NavLink>
          </nav>
          <div className="user">
            {me && (
              <>
                <span className="user-name" title={me.roles.join(', ')}>
                  {me.name || me.username}
                  {me.roles.includes('admin') && <span className="role">admin</span>}
                </span>
                <button type="button" className="button button-ghost" onClick={signOut} disabled={signingOut}>
                  {signingOut ? 'Signing out…' : 'Sign out'}
                </button>
              </>
            )}
          </div>
        </div>
      </header>
      <main className="content">
        <Routes>
          <Route path="/" element={<Navigate to="/files" replace />} />
          <Route path="/files" element={<FilesPage isAdmin={me?.roles.includes('admin') ?? false} />} />
          <Route path="/files/:fileId" element={<FileDetailPage />} />
          <Route path="/upload" element={<UploadPage />} />
          <Route path="*" element={<Navigate to="/files" replace />} />
        </Routes>
      </main>
    </div>
  );
}
