import { defineConfig } from "vite";
import react from "@vitejs/plugin-react";
import path from "node:path";

export default defineConfig({
  base: "./",
  plugins: [react()],
  server: {
    host: "127.0.0.1",
    port: 4183
  },
  resolve: {
    dedupe: ["react", "react-dom"],
    alias: {
      react: path.resolve(import.meta.dirname, "node_modules/react"),
      "react-dom": path.resolve(import.meta.dirname, "node_modules/react-dom"),
      "@contracts": path.resolve(import.meta.dirname, "../../../contracts/generated/ts/index.ts"),
      "@shared": path.resolve(import.meta.dirname, "../../shared/src"),
      "@web-apps": path.resolve(import.meta.dirname, "../../web/apps/src")
    }
  },
  build: {
    outDir: "dist",
    sourcemap: false,
    emptyOutDir: true
  }
});
