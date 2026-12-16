import { useState } from "react";
import { useP3 } from "../P3Context.js";
import { p3Api } from "../p3api.js";
import { ChannelGuideBanner, QaOnlySection, SectionIntro, WorkspaceTabs, useQaMode } from "../GuideKit.js";
import { Bidi, Money } from "../P3Shell.js";

export function PublicWebApp() {
  const { locale, session, overview, t, signInAs, refreshState, announce } = useP3();
  const [qaMode] = useQaMode();
  const [tab, setTab] = useState<"products" | "apply">("products");
  const [applicantName, setApplicantName] = useState("Nadia Hassan El-Masry");
  const [ownershipSummary, setOwnershipSummary] = useState("100% beneficial owner (individual, ORG-1)");
  const [division, setDivision] = useState<"CONV" | "ISL">("CONV");
  const [draftId] = useState("APP-W02-001");
  const [statusMsg, setStatusMsg] = useState<string>("");

  const existingApp = overview?.applications.find((a) => a.applicationId === draftId);

  const handleSaveDraft = async (submitToE01: boolean) => {
    const res = await p3Api.saveApplicationDraft({
      applicationId: draftId,
      applicantName,
      ownershipSummary,
      division,
      submitToE01
    });
    if (res.ok && res.data) {
      await refreshState();
      const msg = submitToE01
        ? locale === "ar"
          ? `تم إرسال الطلب ${res.data.application.applicationId} إلى مسار E01`
          : `Application ${res.data.application.applicationId} handed off to E01 intake`
        : t("w02.draftSaved");
      setStatusMsg(msg);
      announce(msg);
    } else {
      setStatusMsg(locale === "ar" ? (res.error?.messageAr ?? "فشل") : (res.error?.messageEn ?? "Error"));
    }
  };

  return (
    <div className="stack-md" data-testid="public-web-app">
      <ChannelGuideBanner
        titleKey="guide.public.title"
        summaryKey="guide.public.summary"
        stepKeys={["guide.public.s1", "guide.public.s2", "guide.public.s3"]}
        testId="public-guide-banner"
      />
      <WorkspaceTabs
        tabs={[
          { id: "products", label: locale === "ar" ? "الحسابات والمنتجات" : "Accounts & Products" },
          { id: "apply", label: locale === "ar" ? "فتح حساب جديد" : "Open an Account" }
        ]}
        activeId={tab}
        onSelect={(id) => setTab(id as "products" | "apply")}
        testId="public-tabs"
      />

      {(qaMode || tab === "products") && (
      <section className="card" aria-labelledby="w01-heading">
        <h2 id="w01-heading" className="card__title">
          {t("w01.title")}
        </h2>
        <SectionIntro textKey="guide.public.w01Intro" />
        <div className="grid-2">
          <article className="metric-box metric-box--primary" data-testid="w01-conv-card">
            <h3>{t("w01.convCard")}</h3>
            <p>{t("w01.convTerms")}</p>
            <div>
              <Money piastres="1000000" /> · <Bidi mono>10% actual/365</Bidi>
            </div>
          </article>

          <article className="metric-box metric-box--primary" data-testid="w01-isl-card">
            <h3>{t("w01.islCard")}</h3>
            <p>{t("w01.islTerms")}</p>
            <div>
              <Money piastres="1000000" /> + <Money piastres="100000" /> <Bidi mono>(MURABAHA-10)</Bidi>
            </div>
          </article>
        </div>

        <div className="cluster no-print" style={{ marginTop: "0.5rem" }}>
          <button type="button" className="btn btn--primary" onClick={() => setTab("apply")}>
            {locale === "ar" ? "ابدأ طلب فتح حساب الآن" : "Apply for an Account"}
          </button>
        </div>

        <QaOnlySection
          titleEn="QA Verification: Expired Offer Blocking"
          titleAr="اختبار التحقق: حظر العروض المنتهية تلقائياً"
          testId="w01-qa-expired-section"
        >
          <div className="alert alert--warning" data-testid="w01-expired-offer">
            <div className="card__header">
              <strong>{t("w01.expiredTitle")}</strong>
              <span className="status-badge status-badge--REJECTED">{t("w01.expiredBadge")}</span>
            </div>
            <p style={{ margin: 0 }}>{t("w01.expiredReason")}</p>
            <div>
              <button type="button" className="btn" disabled data-testid="w01-expired-apply-btn">
                {t("w01.expiredBadge")}
              </button>
            </div>
          </div>
        </QaOnlySection>
      </section>
      )}

      {(qaMode || tab === "apply") && (
      <section className="card" aria-labelledby="w02-heading" data-testid="w02-application-card">
        <h2 id="w02-heading" className="card__title">
          {t("w02.title")}
        </h2>
        <SectionIntro textKey="guide.public.w02Intro" />
        <div className="grid-2">
          <div className="field">
            <label className="field__label" htmlFor="w02-applicant">
              {t("w02.applicantName")}
            </label>
            <input
              id="w02-applicant"
              className="field__input"
              value={applicantName}
              onChange={(e) => setApplicantName(e.target.value)}
              data-testid="w02-applicant-input"
            />
          </div>
          <div className="field">
            <label className="field__label" htmlFor="w02-ownership">
              {t("w02.ownershipSummary")}
            </label>
            <input
              id="w02-ownership"
              className="field__input"
              value={ownershipSummary}
              onChange={(e) => setOwnershipSummary(e.target.value)}
              data-testid="w02-ownership-input"
            />
          </div>
          <div className="field">
            <label className="field__label" htmlFor="w02-division">
              {t("w02.division")}
            </label>
            <select
              id="w02-division"
              className="field__select"
              value={division}
              onChange={(e) => setDivision(e.target.value as "CONV" | "ISL")}
              data-testid="w02-division-select"
            >
              <option value="CONV">{t("w01.convCard")}</option>
              <option value="ISL">{t("w01.islCard")}</option>
            </select>
          </div>
        </div>

        <div className="cluster no-print">
          <button type="button" className="btn" onClick={() => void handleSaveDraft(false)} data-testid="w02-save-draft-btn">
            {t("w02.saveDraft")}
          </button>
          {!session && (
            <button
              type="button"
              className="btn"
              onClick={() => void signInAs("emp-01")}
              data-testid="w02-auth-resume-btn"
            >
              {t("s01.signInBtn")} <Bidi mono>(emp-01)</Bidi>
            </button>
          )}
          <button
            type="button"
            className="btn btn--primary"
            onClick={() => void handleSaveDraft(true)}
            data-testid="w02-submit-e01-btn"
          >
            {t("w02.submitToE01")}
          </button>
        </div>

        {(statusMsg || existingApp) && (
          <div className="alert alert--info" data-testid="w02-status-box">
            {statusMsg && <div>{statusMsg}</div>}
            {existingApp && (
              <div>
                <Bidi mono>{existingApp.applicationId}</Bidi> · <Bidi mono>{existingApp.status}</Bidi> ·{" "}
                <Bidi mono>{existingApp.division}</Bidi>
              </div>
            )}
          </div>
        )}
      </section>
      )}
    </div>
  );
}
