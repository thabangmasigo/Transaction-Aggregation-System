import react from '@vitejs/plugin-react';
import { defineConfig } from 'vite';

// Built into the gateway's jar (static/), so the UI and the APIs share one origin: no CORS, and the session cookie
// just works. For work on the UI alone, `npm run dev` proxies to a gateway on localhost:8000 (sign in there first).
export default defineConfig({
  plugins: [react()],
  build: {
    outDir: '../target/classes/static',
    emptyOutDir: true,
  },
  server: {
    port: 5173,
    proxy: {
      '/api': 'http://localhost:8000',
      '/logout': 'http://localhost:8000',
      '/oauth2': 'http://localhost:8000',
      '/login': 'http://localhost:8000',
    },
  },
});
