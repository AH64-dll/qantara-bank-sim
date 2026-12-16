import { defineConfig } from "vite";
import react from "@vitejs/plugin-react";
import path from "node:path";

const rootDir = path.resolve(__dirname, "../..");

export default defineConfig({
  plugins: [react()],
  base: "/controller/",
  resolve: {
    alias: {
      "@shared": path.resolve(rootDir, "clients/shared/src"),
      "@contracts": path.resolve(rootDir, "contracts/generated/ts/index.ts"),
      "react": path.resolve(__dirname, "node_modules/react"),
      "react-dom": path.resolve(__dirname, "node_modules/react-dom")
    }
  },
  server: {
    host: "127.0.0.1",
    proxy: {
      "/api": {
        target: `http://127.0.0.1:${process.env.BANK_HTTP_PORT || "18080"}`,
        changeOrigin: false
      }
    }
  },
  build: {
    outDir: "dist",
    emptyOutDir: true
  }
});
