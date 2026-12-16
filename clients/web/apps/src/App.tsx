import { useState } from "react";
import { P3Provider, useP3 } from "./P3Context.js";
import { P3Shell } from "./P3Shell.js";
import { PublicWebApp } from "./apps/PublicWebApp.js";
import { PersonalBankingApp } from "./apps/PersonalBankingApp.js";
import { CorporateBankingApp } from "./apps/CorporateBankingApp.js";
import { EmployeeAndBranchApp } from "./apps/EmployeeAndBranchApp.js";
import "./styles.css";

type WebAppChannel = "public" | "personal" | "corporate" | "employee" | "branch";

function initialChannel(): WebAppChannel {
  if (typeof window === "undefined") return "public";
  const param = new URLSearchParams(window.location.search).get("app");
  if (
    param === "public" ||
    param === "personal" ||
    param === "corporate" ||
    param === "employee" ||
    param === "branch"
  ) {
    return param;
  }
  return "public";
}

function WebAppsRouter() {
  const { t } = useP3();
  const [channel, setChannel] = useState<WebAppChannel>(initialChannel);

  const navItems: Array<{ id: WebAppChannel; label: string }> = [
    { id: "public", label: t("app.public") },
    { id: "personal", label: t("app.personal") },
    { id: "corporate", label: t("app.corporate") },
    { id: "employee", label: t("app.employee") },
    { id: "branch", label: t("app.branch") }
  ];

  const activeTitle = navItems.find((n) => n.id === channel)?.label ?? t("brand.name");

  return (
    <P3Shell
      appTitle={activeTitle}
      navItems={navItems}
      activeNav={channel}
      onSelectNav={(id) => setChannel(id as WebAppChannel)}
      personas={[
        { actorId: "emp-01", labelEn: "Personal Customer", labelAr: "عميل أفراد" },
        { actorId: "corp-prep", labelEn: "Corporate Maker", labelAr: "معد الرواتب" },
        { actorId: "corp-sign", labelEn: "Corporate Signatory", labelAr: "الموقّع المعتمد" },
        { actorId: "staff-ops", labelEn: "Operations Staff", labelAr: "موظف العمليات" },
        { actorId: "branch-mgr-b", labelEn: "Branch Manager", labelAr: "مدير الفرع" },
        { actorId: "tech-ops", labelEn: "Technical Operations", labelAr: "العمليات التقنية" }
      ]}
    >
      {channel === "public" && <PublicWebApp />}
      {channel === "personal" && <PersonalBankingApp />}
      {channel === "corporate" && <CorporateBankingApp />}
      {channel === "employee" && <EmployeeAndBranchApp mode="employee" />}
      {channel === "branch" && <EmployeeAndBranchApp mode="branch" />}
    </P3Shell>
  );
}

export default function App() {
  return (
    <P3Provider>
      <WebAppsRouter />
    </P3Provider>
  );
}
