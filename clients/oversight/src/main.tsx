import { StrictMode } from "react";
import { createRoot } from "react-dom/client";
import "./styles.css";
import { OversightApp } from "./OversightApp.js";

createRoot(document.getElementById("root")!).render(
  <StrictMode>
    <OversightApp />
  </StrictMode>
);
