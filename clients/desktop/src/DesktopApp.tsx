import { useState } from "react";
import { P3Provider, useP3 } from "@web-apps/P3Context.js";
import { P3Shell } from "@web-apps/P3Shell.js";
import { EmployeeAndBranchApp } from "@web-apps/apps/EmployeeAndBranchApp.js";
import { TellerWorkstation } from "./TellerWorkstation.js";
import "@web-apps/styles.css";

type DesktopWorkspace = "teller" | "branch" | "employee";

function initialWorkspace(): DesktopWorkspace {
  if (typeof window === "undefined") return "teller";
  const w = new URLSearchParams(window.location.search).get("workspace");
  if (w === "teller" || w === "branch" || w === "employee") return w;
  return "teller";
}

function DesktopRouter() {
  const { t } = useP3();
  const [workspace, setWorkspace] = useState<DesktopWorkspace>(initialWorkspace);

  const navItems: Array<{ id: DesktopWorkspace; label: string }> = [
    { id: "teller", label: t("app.teller") },
    { id: "branch", label: t("app.branch") },
    { id: "employee", label: t("app.employee") }
  ];

  const title = navItems.find((n) => n.id === workspace)?.label ?? t("app.teller");

  return (
    <P3Shell
      appTitle={title}
      shellLabel="Desktop Shell (Linux x86-64 / Tauri v2)"
      navItems={navItems}
      activeNav={workspace}
      onSelectNav={(id) => setWorkspace(id as DesktopWorkspace)}
      personas={[
        { actorId: "teller-a", labelEn: "Teller Branch A", labelAr: "صراف فرع أ" },
        { actorId: "teller-b", labelEn: "Teller Branch B", labelAr: "صراف فرع ب" },
        { actorId: "branch-mgr-b", labelEn: "Branch Mgr B", labelAr: "مدير فرع ب" },
        { actorId: "staff-ops", labelEn: "Employee Ops", labelAr: "موظف العمليات" },
        { actorId: "tech-ops", labelEn: "Tech Ops E17", labelAr: "العمليات التقنية" }
      ]}
    >
      {workspace === "teller" && <TellerWorkstation />}
      {workspace === "branch" && <EmployeeAndBranchApp mode="branch" />}
      {workspace === "employee" && <EmployeeAndBranchApp mode="employee" />}
    </P3Shell>
  );
}

export default function DesktopApp() {
  return (
    <P3Provider>
      <DesktopRouter />
    </P3Provider>
  );
}
