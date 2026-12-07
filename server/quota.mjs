const calendar = new Intl.DateTimeFormat("en-CA", {
  timeZone: "Europe/Moscow", year: "numeric", month: "2-digit",
});

export function periodAt(now) {
  const parts = calendar.formatToParts(now);
  const year = Number(parts.find(part => part.type === "year").value);
  const month = Number(parts.find(part => part.type === "month").value);
  const next = new Date(Date.UTC(year, month, 1));
  const key = `${year}-${String(month).padStart(2, "0")}`;
  const nextKey = next.toISOString().slice(0, 7);
  return { key, endsAt: Date.parse(`${nextKey}-01T00:00:00+03:00`) };
}

export function quotaFor(firstPeriod, period) {
  return (firstPeriod === period ? 5 : 2) * 1_000_000_000;
}

