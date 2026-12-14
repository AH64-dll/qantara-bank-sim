import { defineConfig } from "vite";
import react from "@vitejs/plugin-react";
import path from "node:path";

export default defineConfig({
  base: "./",
  plugins: [react()],
  server: {
    host: "127.0.0.1",
    port: 4180
  },
  resolve: {
    alias: {
      "@contracts": path.resolve(import.meta.dirname, "../../../contracts/generated/ts/index.ts"),
      "@shared": path.resolve(import.meta.dirname, "../../shared/src")
    }
  },
  build: {
    outDir: "dist",
    sourcemap: false,
    emptyOutDir: true
  }
});
