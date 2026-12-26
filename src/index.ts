/**
 * Notifications the app shows itself, now or at a later time, with buttons, and what the user does with them.
 * Taps and buttons of push messages (`@wefterjs/push-notification`) arrive here too, so an app handles them once.
 */

import { definePlugin, registerHook } from "@wefterjs/core";
import {
  checkBadge,
  checkId,
  checkIds,
  readActionSets,
  readChannel,
  readContent,
  readScheduled,
  type NotificationActionSet,
  type NotificationChannel,
  type NotificationContent,
  type NotificationRecord,
  type NotificationRepeat,
  type ScheduledNotification,
} from "./notifications.js";

export type {
  NotificationAction,
  NotificationActionSet,
  NotificationChannel,
  NotificationContent,
  NotificationRepeat,
  ScheduledNotification,
} from "./notifications.js";

/** Whether the app may show notifications: `prompt` means the user hasn't been asked yet. */
export type NotificationPermission = "granted" | "denied" | "prompt";

/** Whether the app made the notification itself or a server sent it. */
export type NotificationSource = "local" | "push";

/** The notification an event is about. */
interface NotificationEvent {
  id: string;
  data: Record<string, unknown>;
  link?: string;
  source: NotificationSource;
}

/** The user tapped a notification, which opened the app. */
export interface NotificationTapEvent extends NotificationEvent {
  /** Whether the tap started the app, rather than bringing it to the front. */
  launchedApp: boolean;
}

/** The user pressed a button of a notification. */
export interface NotificationActionEvent extends NotificationEvent {
  actionId: string;
  /** What the user typed, for an action with `input`. */
  input?: string;
}

/** A notification of the app itself arrived while the app was open. */
export interface NotificationReceivedEvent extends NotificationEvent {
  title: string;
  body: string;
}

/** A notification that waits for its time. */
export interface ScheduledNotificationInfo {
  id: string;
  title: string;
  body: string;
  data: Record<string, unknown>;
  link?: string;
  /** When it is shown next, in milliseconds since 1970. */
  nextAt: number;
  repeat?: Required<NotificationRepeat>;
  /**
   * `set`: the system shows it at its time. `waiting`: iOS holds only 64 notifications of an app, so this one is
   * handed over once there is room, when the app is opened.
   */
  state: "set" | "waiting";
}

/** A notification the user can still see. */
export interface ShownNotification {
  id: string;
  title: string;
  body: string;
  data: Record<string, unknown>;
  link?: string;
  source: NotificationSource;
}

/** Returned by event listeners; `remove()` stops listening. */
export interface Subscription {
  remove(): void;
}

/** Native methods of the plugin. */
const native = definePlugin<{
  checkPermissions: () => Promise<{ state: NotificationPermission; exactAlarms: boolean }>;
  requestPermissions: () => Promise<{ state: NotificationPermission }>;
  openSettings: (options: { page: string }) => Promise<unknown>;
  createChannel: (options: { channel: Required<NotificationChannel> }) => Promise<unknown>;
  deleteChannel: (options: { id: string }) => Promise<unknown>;
  setActions: (options: { sets: NotificationActionSet[] }) => Promise<unknown>;
  show: (options: { notification: NotificationRecord }) => Promise<unknown>;
  schedule: (options: { notification: NotificationRecord }) => Promise<{ nextAt: number }>;
  getScheduled: () => Promise<{ notifications: ScheduledNotificationInfo[] }>;
  cancel: (options: { ids: string[] }) => Promise<unknown>;
  getShown: () => Promise<{ notifications: ShownNotification[] }>;
  dismiss: (options: { ids: string[] }) => Promise<unknown>;
  setBadge: (options: { count: number }) => Promise<unknown>;
}>("notifications", {
  checkPermissions: true,
  requestPermissions: true,
  openSettings: true,
  createChannel: true,
  deleteChannel: true,
  setActions: true,
  show: true,
  schedule: true,
  getScheduled: true,
  cancel: true,
  getShown: true,
  dismiss: true,
  setBadge: true,
});

/** Makes up an id for a notification without one. */
function newId(): string {
  const bytes = crypto.getRandomValues(new Uint8Array(12));
  return `n-${Array.from(bytes, (byte) => byte.toString(16).padStart(2, "0")).join("")}`;
}

/** The Notifications plugin. */
export const Notifications = {
  /**
   * Whether the app may show notifications. Android 12 and older never ask; there it says whether the user
   * turned them off.
   */
  async checkPermissions(): Promise<NotificationPermission> {
    return (await native.checkPermissions()).state;
  },

  /** Asks the user, if they haven't answered yet. Call it when they turn on something that needs it. */
  async requestPermissions(): Promise<NotificationPermission> {
    return (await native.requestPermissions()).state;
  },

  /** Android: whether `exact: true` is allowed. Always `true` on iOS. */
  async canScheduleExact(): Promise<boolean> {
    return (await native.checkPermissions()).exactAlarms;
  },

  /**
   * Opens the app's notification settings, the only place to allow them after a "no". `"exactAlarms"` opens the
   * page for exact alarms on Android instead.
   */
  async openSettings(page: "notifications" | "exactAlarms" = "notifications"): Promise<void> {
    await native.openSettings({ page });
  },

  /** Android: adds a channel, or changes its name and description. Does nothing on iOS. */
  async createChannel(channel: NotificationChannel): Promise<void> {
    await native.createChannel({ channel: readChannel(channel) });
  },

  /** Android: removes a channel and its notifications. Does nothing on iOS. */
  async deleteChannel(id: string): Promise<void> {
    await native.deleteChannel({ id: checkId(id, "A channel id") });
  },

  /** Sets the buttons notifications can use, replacing all earlier sets. They stay after a restart. */
  async setActions(sets: NotificationActionSet[]): Promise<void> {
    await native.setActions({ sets: readActionSets(sets) });
  },

  /** Shows a notification now and returns its id. */
  async show(notification: NotificationContent): Promise<{ id: string }> {
    const record = readContent(notification, newId);
    await native.show({ notification: record });
    return { id: record.id };
  },

  /** Shows a notification later, even if the app is closed then. Returns its id and first time. */
  async schedule(notification: ScheduledNotification): Promise<{ id: string; nextAt: number }> {
    const record = readScheduled(notification, newId, Date.now());
    const { nextAt } = await native.schedule({ notification: record });
    return { id: record.id, nextAt };
  },

  /** The notifications that wait for their time, soonest first. */
  async getScheduled(): Promise<ScheduledNotificationInfo[]> {
    return (await native.getScheduled()).notifications;
  },

  /** Cancels scheduled notifications. One already on screen stays; see {@link Notifications.dismiss}. */
  async cancel(ids: string[]): Promise<void> {
    await native.cancel({ ids: checkIds(ids) });
  },

  /** The app's notifications the user can still see. */
  async getShown(): Promise<ShownNotification[]> {
    return (await native.getShown()).notifications;
  },

  /** Removes notifications from the screen. A schedule stays. */
  async dismiss(ids: string[]): Promise<void> {
    await native.dismiss({ ids: checkIds(ids) });
  },

  /** iOS: the number on the app icon, 0 to remove it. Does nothing on Android. */
  async setBadge(count: number): Promise<void> {
    await native.setBadge({ count: checkBadge(count) });
  },
};

function listen<T>(event: string, callback: (event: T) => void): Subscription {
  return registerHook(event, callback as (data: unknown) => void);
}

/**
 * Calls `callback` when the user taps a notification, local or push. A tap that opened the app waits until the
 * first listener is there. If the notification has a `link`, `onDeepLink` from `@wefterjs/core` gets it too.
 */
export function onNotificationTap(callback: (event: NotificationTapEvent) => void): Subscription {
  return listen("notifications:tap", callback);
}

/**
 * Calls `callback` when the user presses a button. One pressed while the app is closed is kept, for up to a week,
 * until the app opens; if a background job waits for `notificationAction`, the job gets it instead. Buttons with
 * `opensApp` always come here.
 */
export function onNotificationAction(callback: (event: NotificationActionEvent) => void): Subscription {
  return listen("notifications:action", callback);
}

/** Calls `callback` when a notification of the app itself arrives while the app is open. */
export function onNotificationReceived(callback: (event: NotificationReceivedEvent) => void): Subscription {
  return listen("notifications:received", callback);
}
