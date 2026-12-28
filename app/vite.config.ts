import react from "@vitejs/plugin-react";
import { defineConfig } from "vite";

export default defineConfig({
  plugins: [react()],
  build: {
    // The backend serves the app from its jar.
    outDir: "../backend/control-plane/target/classes/static",
    emptyOutDir: true,
  },
  // "npm run dev" uses the backend that bin/epi-server started.
  server: { proxy: { "/v1": { target: "http://127.0.0.1:7600", ws: true }, "/login": "http://127.0.0.1:7600" } },
});
