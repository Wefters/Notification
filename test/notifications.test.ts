import { describe, expect, it } from "vitest";
import {
  checkLink,
  readActionSets,
  readChannel,
  readContent,
  readScheduled,
  type NotificationContent,
  type ScheduledNotification,
} from "../src/notifications.js";

const NOW = Date.UTC(2027, 0, 1);
const newId = () => "made-up";
const content = (fields: Partial<NotificationContent> = {}) => readContent({ title: "Hello", ...fields }, newId);
const scheduled = (fields: Record<string, unknown>) =>
  readScheduled({ title: "Hello", ...fields } as ScheduledNotification, newId, NOW);

const codeOf = (work: () => unknown): string => {
  try {
    work();
  } catch (error) {
    return (error as { code: string }).code;
  }
  return "no error";
};

describe("readContent", () => {
  it("fills in what is left out", () => {
    expect(content()).toEqual({ id: "made-up", title: "Hello", body: "", sound: true, foreground: "show", data: {} });
  });

  it("keeps everything else", () => {
    const all = {
      id: "order-5",
      title: "Order shipped",
      body: "Arriving Tuesday",
      link: "/orders/5?tab=track#map",
      data: { orderId: 5, tags: ["a"] },
      actions: "message",
      channel: "orders",
      sound: false,
      group: "orders",
      image: "/images/parcel.png",
      badge: 3,
      foreground: "silent" as const,
    };
    expect(content(all)).toEqual(all);
  });

  it("keeps data as JSON would", () => {
    expect(content({ data: { at: new Date(0), gone: undefined } }).data).toEqual({ at: "1970-01-01T00:00:00.000Z" });
  });

  it.each<[string, Partial<NotificationContent>]>([
    ["INVALID_TITLE", { title: " " }],
    ["INVALID_ID", { id: "" }],
    ["INVALID_ID", { id: "a\u001fb" }],
    ["INVALID_BADGE", { badge: -1 }],
    ["INVALID_BADGE", { badge: 1.5 }],
    ["INVALID_FOREGROUND", { foreground: "hidden" as "show" }],
    ["INVALID_IMAGE", { image: "https://example.com/a.png" }],
    ["INVALID_IMAGE", { image: "//example.com/a.png" }],
    ["INVALID_DATA", { data: [1] as unknown as Record<string, unknown> }],
    ["NOTIFICATION_TOO_LARGE", { data: { text: "x".repeat(65 * 1024) } }],
  ])("rejects with %s for %o", (code, fields) => {
    expect(codeOf(() => content(fields))).toBe(code);
  });
});

describe("checkLink", () => {
  it.each(["/", "/orders/5", "/a//b", "/search?q=x&y=https://example.com", "/grüße"])("allows %s", (link) => {
    expect(checkLink(link)).toBe(link);
  });

  it.each(["orders", "//evil.com", "/\\evil.com", "https://evil.com", "javascript:alert(1)", "/a b", "/a\nb", "", null])(
    "refuses %s",
    (link) => {
      expect(codeOf(() => checkLink(link))).toBe("INVALID_LINK");
    },
  );
});

describe("readScheduled", () => {
  it("reads a moment as a Date or milliseconds", () => {
    expect(scheduled({ at: new Date(NOW + 1000) }).at).toBe(NOW + 1000);
    expect(scheduled({ at: NOW + 1000.4, exact: true })).toMatchObject({ at: NOW + 1000, exact: true });
  });

  it("repeats every day unless told which", () => {
    expect(scheduled({ repeat: { hour: 10, minute: 0 } }).repeat).toEqual({
      hour: 10,
      minute: 0,
      weekdays: [0, 1, 2, 3, 4, 5, 6],
    });
    expect(scheduled({ repeat: { hour: 0, minute: 59, weekdays: [5, 1, 5] } }).repeat?.weekdays).toEqual([1, 5]);
  });

  it.each([
    {},
    { at: NOW + 1000, repeat: { hour: 1, minute: 1 } },
    { at: NOW - 1 },
    { at: new Date("no date") },
    { at: "2027-01-04" },
    { repeat: { hour: 24, minute: 0 } },
    { repeat: { hour: 1, minute: 60 } },
    { repeat: { hour: 1, minute: 0, weekdays: [] } },
    { repeat: { hour: 1, minute: 0, weekdays: [7] } },
  ])("rejects %o", (fields) => {
    expect(codeOf(() => scheduled(fields))).toBe("INVALID_TIME");
  });
});

describe("readActionSets", () => {
  it("gives the stored form", () => {
    const sets = readActionSets([
      { id: "message", actions: [{ id: "reply", title: "Reply", input: {} }, { id: "open", title: "Open", opensApp: true }] },
    ]);
    expect(sets).toEqual([
      {
        id: "message",
        actions: [
          { id: "reply", title: "Reply", opensApp: false, input: { placeholder: "" } },
          { id: "open", title: "Open", opensApp: true },
        ],
      },
    ]);
  });

  it("refuses sets that couldn't work", () => {
    const action = (id: string) => ({ id, title: id });
    const four = ["a", "b", "c", "d"].map(action);
    expect(codeOf(() => readActionSets([{ id: "x", actions: [] }]))).toBe("INVALID_ACTIONS");
    expect(codeOf(() => readActionSets([{ id: "x", actions: four }]))).toBe("INVALID_ACTIONS");
    expect(codeOf(() => readActionSets([{ id: "x", actions: [action("a"), action("a")] }]))).toBe("INVALID_ACTIONS");
    expect(codeOf(() => readActionSets([{ id: "x", actions: [{ id: "a", title: "" }] }]))).toBe("INVALID_ACTIONS");
    const set = { id: "x", actions: [action("a")] };
    expect(codeOf(() => readActionSets([set, set]))).toBe("INVALID_ACTIONS");
  });
});

describe("readChannel", () => {
  it("fills in what is left out and checks the rest", () => {
    expect(readChannel({ id: "orders", name: "Orders" })).toEqual({
      id: "orders",
      name: "Orders",
      description: "",
      importance: "default",
      sound: true,
      vibration: true,
    });
    expect(codeOf(() => readChannel({ id: "orders", name: "" }))).toBe("INVALID_CHANNEL");
    expect(codeOf(() => readChannel({ id: "o", name: "O", importance: "urgent" as "high" }))).toBe("INVALID_CHANNEL");
  });
});
