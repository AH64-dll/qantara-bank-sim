import { StrictMode } from "react";
import { createRoot } from "react-dom/client";
import MobileApp from "./MobileApp.js";

createRoot(document.getElementById("root")!).render(
  <StrictMode>
    <MobileApp />
  </StrictMode>
);
