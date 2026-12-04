/**
 * Limits access-code attempts on POST /auth/login.
 *
 * Without a limit the access code could be guessed as fast as the server
 * computes bcrypt, and a flood of attempts ran that many bcrypt jobs at
 * once on the event loop, in the same process that proxies sync.
 *
 *   - One verification at a time. Attempts that arrive meanwhile wait their
 *     turn (two devices logging in at the same moment both succeed); more
 *     than MAX_PENDING at once are turned away.
 *   - After FREE_FAILURES wrong codes in a row every further wrong code
 *     blocks all attempts for a while: 1 s, doubling up to MAX_LOCK_MS.
 *   - A correct code, or RESET_AFTER_MS without a wrong one, starts over.
 *
 * The limit is global, not per client address: there is one access code and
 * no user name, so a per-address limit is bypassed by changing addresses,
 * and behind a reverse proxy all clients share one address anyway. The
 * price: someone who keeps sending wrong codes keeps the login blocked.
 * Signed-in browsers are not affected, they renew their token with the
 * session cookie (/auth/session).
 */

const FREE_FAILURES = 5;
const BASE_LOCK_MS = 1_000;
const MAX_LOCK_MS = 60_000;
const RESET_AFTER_MS = 15 * 60_000;
const MAX_PENDING = 10;

/** The attempt ran (`ok`), or was turned away for `retryAfter` seconds. */
export type LoginAttempt = { ok: boolean } | { retryAfter: number };

export class LoginLimiter {
  private failures = 0;
  private lastFailureAt = 0;
  private lockedUntil = 0;
  /** Attempts being verified or waiting their turn. */
  private pending = 0;
  private tail: Promise<unknown> = Promise.resolve();

  constructor(private readonly now: () => number = Date.now) {}

  /** Run `verify` (true for the correct code) under the limit. */
  attempt(verify: () => Promise<boolean>): Promise<LoginAttempt> {
    const blocked = this.blockedSeconds();
    if (blocked > 0) return Promise.resolve({ retryAfter: blocked });
    if (this.pending >= MAX_PENDING) return Promise.resolve({ retryAfter: 1 });

    this.pending += 1;
    const run = this.tail.then(async (): Promise<LoginAttempt> => {
      try {
        // A block may have started while this attempt waited its turn.
        const blockedNow = this.blockedSeconds();
        if (blockedNow > 0) return { retryAfter: blockedNow };
        let ok = false;
        try {
          ok = await verify();
        } finally {
          this.record(ok);
        }
        return { ok };
      } finally {
        this.pending -= 1;
      }
    });
    this.tail = run.catch(() => undefined);
    return run;
  }

  private blockedSeconds(): number {
    const remaining = this.lockedUntil - this.now();
    return remaining > 0 ? Math.ceil(remaining / 1000) : 0;
  }

  private record(ok: boolean): void {
    if (ok) {
      this.failures = 0;
      return;
    }
    const now = this.now();
    if (now - this.lastFailureAt > RESET_AFTER_MS) this.failures = 0;
    this.failures += 1;
    this.lastFailureAt = now;
    if (this.failures >= FREE_FAILURES) {
      // Cap the exponent as well: the counter grows for as long as wrong
      // codes keep coming.
      const doublings = Math.min(this.failures - FREE_FAILURES, 16);
      this.lockedUntil = now + Math.min(BASE_LOCK_MS * 2 ** doublings, MAX_LOCK_MS);
    }
  }
}
