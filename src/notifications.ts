/**
 * Turns the notifications an app describes into the plain form native code stores, and checks them first, so a
 * mistake is reported where it was made and not when the notification should have appeared.
 */

import { WefterBridgeError, type WefterErrorCode } from "@wefterjs/core";

/** What a notification shows and does. */
export interface NotificationContent {
  /** Names the notification. Showing or scheduling the same id again replaces it. Made up when left out. */
  id?: string;
  title: string;
  body?: string;
  /** The page a tap opens, such as `/orders/5`. Only pages of the app itself. */
  link?: string;
  /** Your own values, handed back with the tap. Kept as JSON. */
  data?: Record<string, unknown>;
  /** A set of buttons from {@link Notifications.setActions}. */
  actions?: string;
  /** Android: the channel from {@link Notifications.createChannel}. */
  channel?: string;
  /** `false` shows it without a sound. */
  sound?: boolean;
  /** Notifications with the same group are stacked together. */
  group?: string;
  /** A picture: a file of the web app such as `/images/parcel.png`, or a `file://` path. */
  image?: string;
  /** iOS: the number on the app icon once this notification arrives. 0 removes it. */
  badge?: number;
  /** While the app is open: `show` it (the default), or be `silent` and only call `onNotificationReceived`. */
  foreground?: "show" | "silent";
}

/** A time of day, by the phone's clock wherever it is. */
export interface NotificationRepeat {
  /** 0 to 23. */
  hour: number;
  /** 0 to 59. */
  minute: number;
  /** 0 (Sunday) to 6 (Saturday), like `Date.getDay()`. Every day when left out. */
  weekdays?: number[];
}

/** A notification that is shown later: once `at` a moment, or again and again. */
export type ScheduledNotification = NotificationContent & {
  /**
   * Android: show it at the exact minute instead of about then. Needs `notifications.exactAlarms` in
   * `wefter.config.json` and the user's permission; rejects with `EXACT_ALARM_DENIED` otherwise.
   */
  exact?: boolean;
} & ({ at: Date | number; repeat?: undefined } | { repeat: NotificationRepeat; at?: undefined });

/** A button on a notification. */
export interface NotificationAction {
  id: string;
  title: string;
  /** Lets the user type a text instead of only pressing. */
  input?: { placeholder?: string };
  /** Opens the app. Without it, the button works in the background. */
  opensApp?: boolean;
}

/** Buttons that notifications use by the set's id. */
export interface NotificationActionSet {
  id: string;
  /** At most 3; Android shows no more. */
  actions: NotificationAction[];
}

/** An Android notification channel, which the user can turn off or change in the system settings. */
export interface NotificationChannel {
  id: string;
  /** Shown to the user in the system settings. */
  name: string;
  description?: string;
  /**
   * `high` also slides in over other apps, `default` makes a sound, `low` is silent, `min` stays out of the status
   * bar. Once a channel exists, only the user can raise it.
   */
  importance?: "min" | "low" | "default" | "high";
  /** `false` makes the channel silent. */
  sound?: boolean;
  vibration?: boolean;
}

/** The stored form of a notification, the same on both platforms. Fields that aren't set are left out. */
export interface NotificationRecord {
  id: string;
  title: string;
  body: string;
  sound: boolean;
  foreground: "show" | "silent";
  data: Record<string, unknown>;
  link?: string;
  actions?: string;
  channel?: string;
  group?: string;
  image?: string;
  badge?: number;
  exact?: boolean;
  at?: number;
  repeat?: { hour: number; minute: number; weekdays: number[] };
}

/** A notification is kept in the app's files and handed to the system, which limits its size. */
const MAX_BYTES = 64 * 1024;

/** Throws the kind of error a failed native call throws. */
function fail(code: string, message: string): never {
  throw new WefterBridgeError(code as WefterErrorCode, message);
}

/** Checks an id: anything short, without control characters. */
export function checkId(id: unknown, what = "A notification id"): string {
  // eslint-disable-next-line no-control-regex
  if (typeof id !== "string" || id.trim() === "" || id.length > 128 || /[\u0000-\u001f]/.test(id)) {
    fail("INVALID_ID", `${what} is 1 to 128 characters of text.`);
  }
  return id;
}

/** Checks a list of ids. */
export function checkIds(ids: unknown): string[] {
  if (!Array.isArray(ids)) return fail("INVALID_ID", "Pass a list of ids.");
  return ids.map((id) => checkId(id));
}

/**
 * Checks a link: a path inside the app. Anything that could lead to another site is refused, as the text may come
 * from a message.
 */
export function checkLink(link: unknown): string {
  // eslint-disable-next-line no-control-regex
  if (typeof link !== "string" || !/^\/(?![/\\])[^\s\\\u0000-\u001f]*$/.test(link)) {
    fail("INVALID_LINK", `"link" is a page of the app that starts with one "/", such as "/orders/5".`);
  }
  return link;
}

function toJson(value: unknown): Record<string, unknown> {
  try {
    const json = JSON.parse(JSON.stringify(value ?? {})) as unknown;
    if (json !== null && typeof json === "object" && !Array.isArray(json)) return json as Record<string, unknown>;
  } catch {
    // Reported below.
  }
  return fail("INVALID_DATA", `"data" is an object that can be saved as JSON.`);
}

/** Checks what a notification shows and gives its stored form. */
export function readContent(content: NotificationContent, newId: () => string): NotificationRecord {
  if (typeof content?.title !== "string" || content.title.trim() === "") {
    fail("INVALID_TITLE", "A notification needs a title.");
  }
  const { badge, foreground = "show", image } = content;
  if (badge !== undefined) checkBadge(badge);
  if (foreground !== "show" && foreground !== "silent") {
    fail("INVALID_FOREGROUND", '"foreground" is "show" or "silent".');
  }
  if (image !== undefined && (typeof image !== "string" || !/^(\/(?!\/)|file:\/\/\/)/.test(image))) {
    fail("INVALID_IMAGE", `"image" is a file of the app such as "/images/parcel.png", or a file:// path.`);
  }
  const record: NotificationRecord = {
    id: checkId(content.id ?? newId()),
    title: content.title,
    body: String(content.body ?? ""),
    sound: content.sound !== false,
    foreground,
    data: toJson(content.data),
  };
  if (content.link !== undefined) record.link = checkLink(content.link);
  if (content.actions !== undefined) record.actions = checkId(content.actions, "An action set id");
  if (content.channel !== undefined) record.channel = checkId(content.channel, "A channel id");
  if (content.group !== undefined) record.group = checkId(content.group, "A group");
  if (image !== undefined) record.image = image;
  if (badge !== undefined) record.badge = badge;
  if (JSON.stringify(record).length > MAX_BYTES) {
    fail("NOTIFICATION_TOO_LARGE", "A notification can hold 64 KB. Put an id in its data and load the rest later.");
  }
  return record;
}

const isWhole = (value: unknown, min: number, max: number): value is number =>
  Number.isInteger(value) && (value as number) >= min && (value as number) <= max;

/** Checks a number for the app icon. */
export function checkBadge(count: unknown): number {
  if (!isWhole(count, 0, 99_999)) fail("INVALID_BADGE", "A badge is a whole number, 0 to remove it.");
  return count;
}

/** Checks a scheduled notification and gives its stored form. */
export function readScheduled(notification: ScheduledNotification, newId: () => string, now: number): NotificationRecord {
  const record = readContent(notification, newId);
  const { at, repeat } = notification;
  if ((at === undefined) === (repeat === undefined)) {
    fail("INVALID_TIME", 'A scheduled notification needs either "at" or "repeat".');
  }
  if (at !== undefined) {
    const time = at instanceof Date ? at.getTime() : at;
    if (typeof time !== "number" || !Number.isFinite(time)) fail("INVALID_TIME", '"at" is a Date or milliseconds.');
    if (time <= now) fail("INVALID_TIME", '"at" is in the past. Use show() for now.');
    record.at = Math.round(time);
  }
  if (repeat !== undefined) {
    const weekdays = [...new Set(repeat.weekdays ?? [0, 1, 2, 3, 4, 5, 6])].sort();
    if (!isWhole(repeat.hour, 0, 23) || !isWhole(repeat.minute, 0, 59)) {
      fail("INVALID_TIME", '"repeat" needs an hour from 0 to 23 and a minute from 0 to 59.');
    }
    if (weekdays.length === 0 || !weekdays.every((day) => isWhole(day, 0, 6))) {
      fail("INVALID_TIME", '"weekdays" are numbers from 0 (Sunday) to 6 (Saturday).');
    }
    record.repeat = { hour: repeat.hour, minute: repeat.minute, weekdays };
  }
  if (notification.exact === true) record.exact = true;
  return record;
}

/** Checks button sets and gives their stored form. */
export function readActionSets(sets: NotificationActionSet[]): NotificationActionSet[] {
  if (!Array.isArray(sets)) return fail("INVALID_ACTIONS", "Pass a list of action sets.");
  const ids = new Set<string>();
  return sets.map((set) => {
    const id = checkId(set?.id, "An action set id");
    if (ids.has(id)) fail("INVALID_ACTIONS", `There are two action sets named "${id}".`);
    ids.add(id);
    const actions = set.actions;
    if (!Array.isArray(actions) || actions.length < 1 || actions.length > 3) {
      fail("INVALID_ACTIONS", `Action set "${id}" needs 1 to 3 actions.`);
    }
    if (new Set(actions.map((action) => action.id)).size !== actions.length) {
      fail("INVALID_ACTIONS", `Two actions of set "${id}" have the same id.`);
    }
    return {
      id,
      actions: actions.map((action) => {
        if (typeof action.title !== "string" || action.title.trim() === "") {
          fail("INVALID_ACTIONS", `Every action of set "${id}" needs a title.`);
        }
        return {
          id: checkId(action.id, "An action id"),
          title: action.title,
          opensApp: action.opensApp === true,
          ...(action.input ? { input: { placeholder: String(action.input.placeholder ?? "") } } : {}),
        };
      }),
    };
  });
}

/** Checks a channel and gives the form native code expects. */
export function readChannel(channel: NotificationChannel): Required<NotificationChannel> {
  const id = checkId(channel?.id, "A channel id");
  if (typeof channel.name !== "string" || channel.name.trim() === "") {
    fail("INVALID_CHANNEL", `Channel "${id}" needs a name, which the user sees in the system settings.`);
  }
  const importance = channel.importance ?? "default";
  if (!["min", "low", "default", "high"].includes(importance)) {
    fail("INVALID_CHANNEL", '"importance" is "min", "low", "default" or "high".');
  }
  return {
    id,
    name: channel.name,
    description: channel.description ?? "",
    importance,
    sound: channel.sound !== false,
    vibration: channel.vibration !== false,
  };
}
