import type { ProxyOptions } from 'vite';

import tailwindcss from '@tailwindcss/vite';
import react from '@vitejs/plugin-react';
import { fileURLToPath } from 'node:url';
import { defineConfig } from 'vitest/config';

const testMode = process.env.TEST_MODE;
const base = process.env.VITE_BASE_PATH || '/';

// The control-plane preview proxy is only needed when this UI is served from the origin root.
// A base-aware app is itself served under /preview/...; proxying that path back to the control
// plane would shadow the app's own routes and assets.
const proxy: Record<string, ProxyOptions> = {
  '/api': {
    changeOrigin: true,
    target: 'http://localhost:8080',
  },
  '/attachments': {
    changeOrigin: true,
    target: 'http://localhost:8080',
  },
  '/ws': {
    target: 'ws://localhost:8080',
    ws: true,
  },
};
if (base === '/') {
  proxy['/preview'] = { changeOrigin: true, target: 'http://localhost:8080' };
}

// https://vite.dev/config/
export default defineConfig({
  base,
  plugins: [
    tailwindcss(),
    react(),
  ],
  resolve: {
    alias: {
      '@': fileURLToPath(new URL('./src', import.meta.url)),
    },
  },
  server: {
    host: true,
    proxy,
  },
  test: {
    chaiConfig: {
      showDiff: testMode !== 'summary'
    },
    coverage: {
      exclude: [
        'node_modules/**',
        'dist/**',
        'tests/**',
        'src/main.tsx',
        'src/vite-env.d.ts'
      ],
      provider: 'v8',
      reporter: ['text', 'json', 'json-summary', 'lcov'],
      thresholds: {
        branches: 75,
        functions: 80,
        lines: 85,
        statements: 85
      },
    },
    environment: 'jsdom',
    exclude: ['tests.e2e/**', '**/node_modules/**', '**/dist/**'],
    globals: true,
    onStackTrace: (_error, frame) => {
      if (testMode === 'summary') return false;
      if (testMode === 'full') return true;
      return !(frame.file.includes('node_modules') || frame.file.startsWith('node:'));
    },
    setupFiles: ['./tests/setup.ts'],
    testTimeout: 15000,
    typecheck: {
      tsconfig: './tsconfig.test.json',
    }
  },
});
