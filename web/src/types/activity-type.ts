/**
 * Single source of truth for the wire `activityType` closed set. Every surface
 * that accepts an activity type (zod registry, WebSocket types, store) derives
 * from this list so a new value lands everywhere at once.
 */
export const WIRE_ACTIVITY_TYPES = [
  'THINKING',
  'RESEARCH',
  'EDITED',
  'END_TURN',
  'SLEEP',
  'RESUME',
  'COMMAND',
  'MESSAGE',
  'ELICITATION',
  'PLAN',
  'ERROR',
  'WARNING',
  'PUBLISH',
  'ATTACHMENT',
  'PREVIEW',
] as const

export type WireActivityType = (typeof WIRE_ACTIVITY_TYPES)[number]
