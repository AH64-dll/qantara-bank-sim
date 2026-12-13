import React from "react";
import { createRoot } from "react-dom/client";
import "./tokens.css";
import "./styles.css";
import { App } from "./App.js";

const container = document.getElementById("root");
if (!container) {
  throw new Error("Root mount element #root not found");
}

createRoot(container).render(
  <React.StrictMode>
    <App />
  </React.StrictMode>
);
