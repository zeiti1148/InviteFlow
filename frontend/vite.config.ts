import { defineConfig } from "vite";
import react from "@vitejs/plugin-react";
const target = process.env.INVITE_BACKEND_URL || "http://127.0.0.1:8082";
const proxy = { "/api": target, "/user": target };
export default defineConfig({
  plugins: [react()],
  server: { host: "127.0.0.1", port: 5178, strictPort: true, proxy },
  preview: { host: "127.0.0.1", port: 4178, proxy },
});
