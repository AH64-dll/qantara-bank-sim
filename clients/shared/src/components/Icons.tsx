export type IconName =
  | "simulation-flask"
  | "clock"
  | "check-circle"
  | "arrows-sync"
  | "shield-check"
  | "x-octagon"
  | "undo-arrow"
  | "wifi-alert"
  | "arrow-forward"
  | "arrow-back"
  | "lock-shield"
  | "printer";

const MIRROR_IN_RTL = new Set<IconName>(["arrow-forward", "arrow-back", "undo-arrow"]);

export function Icon({
  name,
  size = 16,
  className = ""
}: {
  name: IconName;
  size?: number;
  className?: string;
}) {
  const mirrorClass = MIRROR_IN_RTL.has(name) ? "icon-mirror-rtl" : "";
  const classes = ["icon-svg", mirrorClass, className].filter(Boolean).join(" ");

  return (
    <svg
      width={size}
      height={size}
      viewBox="0 0 20 20"
      fill="none"
      stroke="currentColor"
      strokeWidth="1.8"
      strokeLinecap="round"
      strokeLinejoin="round"
      aria-hidden="true"
      className={classes}
    >
      {name === "simulation-flask" && (
        <>
          <path d="M7.5 3h5M8.5 3v4.2L4.2 15a1.5 1.5 0 0 0 1.3 2.2h9a1.5 1.5 0 0 0 1.3-2.2l-4.3-7.8V3" />
          <path d="M6.4 12.5h7.2" />
        </>
      )}
      {name === "clock" && (
        <>
          <circle cx="10" cy="10" r="7.5" />
          <path d="M10 6v4.2l2.8 1.8" />
        </>
      )}
      {name === "check-circle" && (
        <>
          <circle cx="10" cy="10" r="7.5" />
          <path d="M6.8 10.2l2.2 2.2 4.3-4.6" />
        </>
      )}
      {name === "arrows-sync" && (
        <>
          <path d="M15.5 7.5A6 6 0 0 0 5 6.3L3.5 7.8" />
          <path d="M3.5 4.5v3.3h3.3" />
          <path d="M4.5 12.5A6 6 0 0 0 15 13.7l1.5-1.5" />
          <path d="M16.5 15.5v-3.3h-3.3" />
        </>
      )}
      {name === "shield-check" && (
        <>
          <path d="M10 2.5L4 5v4.8c0 3.7 2.5 6.8 6 7.7 3.5-.9 6-4 6-7.7V5l-6-2.5z" />
          <path d="M7.2 10.2l2 2 3.8-4" />
        </>
      )}
      {name === "x-octagon" && (
        <>
          <path d="M6.5 2.5h7l4 4v7l-4 4h-7l-4-4v-7l4-4z" />
          <path d="M7.5 7.5l5 5M12.5 7.5l-5 5" />
        </>
      )}
      {name === "undo-arrow" && (
        <>
          <path d="M6.5 7H13a4 4 0 1 1 0 8H8.5" />
          <path d="M8.5 4.5L5.5 7l3 2.5" />
        </>
      )}
      {name === "wifi-alert" && (
        <>
          <path d="M3 8.2a10.5 10.5 0 0 1 14 0" />
          <path d="M5.8 11a6.5 6.5 0 0 1 8.4 0" />
          <circle cx="10" cy="14.8" r="1.1" fill="currentColor" stroke="none" />
          <path d="M15.5 12v3.5" />
        </>
      )}
      {name === "arrow-forward" && (
        <>
          <path d="M4 10h12" />
          <path d="M11.5 5.5L16 10l-4.5 4.5" />
        </>
      )}
      {name === "arrow-back" && (
        <>
          <path d="M16 10H4" />
          <path d="M8.5 5.5L4 10l4.5 4.5" />
        </>
      )}
      {name === "lock-shield" && (
        <>
          <rect x="4.5" y="9" width="11" height="8" rx="1.8" />
          <path d="M7 9V6.5a3 3 0 1 1 6 0V9" />
        </>
      )}
      {name === "printer" && (
        <>
          <path d="M6 7V3.5h8V7" />
          <rect x="3.5" y="7" width="13" height="6.5" rx="1.5" />
          <path d="M6 12v4.5h8V12" />
        </>
      )}
    </svg>
  );
}
