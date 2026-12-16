import { useState } from "react";
import { P3Provider, useP3 } from "@web-apps/P3Context.js";
import { SectionIntro } from "@web-apps/GuideKit.js";
import { Bidi, P3Shell } from "@web-apps/P3Shell.js";
import { PersonalBankingApp } from "@web-apps/apps/PersonalBankingApp.js";
import { CorporateBankingApp } from "@web-apps/apps/CorporateBankingApp.js";
import "@web-apps/styles.css";
import "./styles.css";

type MobileMode = "personal" | "corporate";
type MobilePlatform = "android" | "ios" | "tablet";

function initialMode(): MobileMode {
  if (typeof window === "undefined") return "personal";
  return new URLSearchParams(window.location.search).get("mode") === "corporate" ? "corporate" : "personal";
}

function initialPlatform(): MobilePlatform {
  if (typeof window === "undefined") return "android";
  const p = new URLSearchParams(window.location.search).get("platform");
  if (p === "ios" || p === "tablet") return p;
  return "android";
}

function MobileContent() {
  const { t } = useP3();
  const [mode, setMode] = useState<MobileMode>(initialMode);
  const [platform] = useState<MobilePlatform>(initialPlatform);

  const navItems: Array<{ id: MobileMode; label: string }> = [
    { id: "personal", label: t("app.personal") },
    { id: "corporate", label: t("app.corporate") }
  ];

  const title = navItems.find((n) => n.id === mode)?.label ?? t("app.personal");

  return (
    <div className="mobile-preview-frame" data-testid="mobile-preview-app" data-platform={platform}>
      <P3Shell
        appTitle={title}
        shellLabel={t("nav.mobileParityTarget")}
        navItems={navItems}
        activeNav={mode}
        onSelectNav={(id) => setMode(id as MobileMode)}
        personas={[
          { actorId: "emp-01", labelEn: "Employee Personal (emp-01)", labelAr: "حساب الأفراد (emp-01)" },
          { actorId: "corp-prep", labelEn: "Corp Preparer", labelAr: "معد الرواتب" },
          { actorId: "corp-sign", labelEn: "Corp Mobile Approver", labelAr: "معتمد الرواتب" }
        ]}
      >
        <div className="cluster no-print" data-testid="mobile-platform-strip">
          <span className="mobile-platform-badge">
            {t("nav.mobileParityTarget")}: <Bidi mono>{platform.toUpperCase()}</Bidi>
          </span>
          <SectionIntro textKey="guide.mobile.intro" />
        </div>
        {mode === "personal" ? <PersonalBankingApp /> : <CorporateBankingApp />}
      </P3Shell>
    </div>
  );
}

export default function MobileApp() {
  return (
    <P3Provider>
      <MobileContent />
    </P3Provider>
  );
}
