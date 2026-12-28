import { defineConfig } from "@playwright/test";

// tests/end-to-end.sh runs this against a backend with everything around it.
export default defineConfig({
  testDir: "test",
  timeout: 90_000,
  expect: { timeout: 30_000 },
  reporter: "list",
  use: {
    baseURL: process.env.EPI_URL,
    launchOptions: { executablePath: process.env.EPI_CHROMIUM },
    screenshot: "only-on-failure",
  },
});
