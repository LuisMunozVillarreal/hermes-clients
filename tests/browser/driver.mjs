import { createRequire } from 'node:module';

// Use the Playwright version pinned by the renderer build.
export const { chromium } = createRequire(new URL('../../web/build/package.json', import.meta.url))('playwright-core');
