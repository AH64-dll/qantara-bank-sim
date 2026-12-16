import { StrictMode } from "react";
import { createRoot } from "react-dom/client";
import "./styles.css";
import { ControllerApp } from "./ControllerApp.js";

createRoot(document.getElementById("root")!).render(
  <StrictMode>
    <ControllerApp />
  </StrictMode>
);
