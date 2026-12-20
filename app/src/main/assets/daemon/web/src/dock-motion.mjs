export const DOCK_IDLE_HIDE_MS = 3000;
export const SWIPE_REVEAL_MIN_DIST_PX = 68;
export const SWIPE_REVEAL_MIN_VELOCITY = 0.42;

export function shouldRevealDockOnSwipe({
  dx = 0,
  dy = 0,
  durationMs = 0,
  minDist = SWIPE_REVEAL_MIN_DIST_PX,
  minVelocity = SWIPE_REVEAL_MIN_VELOCITY,
} = {}) {
  const dist = Math.hypot(Number(dx) || 0, Number(dy) || 0);
  const dt = Math.max(1, Number(durationMs) || 0);
  const velocity = dist / dt;
  return dist >= minDist && velocity >= minVelocity;
}
