import { defineConfig } from "vite";
import react from "@vitejs/plugin-react";
import { fileURLToPath, URL } from "node:url";
import { corpusPlugin } from "./dev/corpus";
import { demoLoginPlugin } from "./dev/demoLogin";

export default defineConfig({
  plugins: [react(), demoLoginPlugin(), corpusPlugin()],
  server: {
    port: 5173,
    proxy: {
      "/api": {
        target: "http://localhost:8080",
        changeOrigin: true
      }
    }
  },
  resolve: {
    alias: {
      "@": fileURLToPath(new URL("./src", import.meta.url))
    }
  }
});
