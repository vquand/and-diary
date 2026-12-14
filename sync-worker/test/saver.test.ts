import assert from "node:assert/strict";
import { describe, it } from "node:test";
// @ts-expect-error: plain JS module served as-is to browsers, no type declarations.
import { AuthError, ConflictError, createSaver } from "../web/saver.js";

/** A saver whose writes wait until the test releases them, recording what each one saw. */
function harness(failWith: (n: number) => Error | null = () => null) {
  const log: string[] = [];
  let page = 0; // the page version the editor holds
  const writes: number[] = []; // the page version each write sent
  const release: Array<() => void> = [];
  const saver = createSaver({
    delayMs: 5,
    write: () =>
      new Promise<void>((resolve, reject) => {
        const n = writes.push(page);
        const error = failWith(n);
        release.push(() => (error ? reject(error) : resolve()));
      }),
    onStatus: (text: string) => log.push(text),
    onAuth: () => log.push("auth"),
    onConflict: () => log.push("conflict"),
  });
  const edit = () => {
    page++;
    saver.changed();
  };
  const tick = () => new Promise((r) => setTimeout(r, 50)); // well past delayMs, even on a busy CI machine
  return { saver, edit, writes, release, log, tick };
}

describe("day editor saver", () => {
  it("saves an edit made while a save is in flight, and flush waits for it", async () => {
    const h = harness();
    h.edit();
    await h.tick(); // first save starts with page 1
    h.edit(); // page 2 while page 1 is in flight
    const done = h.saver.flush();
    h.release.shift()!();
    await h.tick();
    assert.deepEqual(h.writes, [1, 2]);
    h.release.shift()!();
    await done;
    assert.equal(h.saver.dirty, false);
    assert.equal(h.log.at(-1), "Saved");
  });

  it("gives up once when offline instead of retrying forever, and flush returns", async () => {
    const h = harness(() => new Error("offline"));
    h.edit();
    await h.tick();
    h.edit();
    await h.tick(); // its timer fires while the first save is in flight, so a save is queued
    const done = h.saver.flush();
    h.release.shift()!();
    const outcome = await Promise.race([done.then(() => "done"), new Promise((r) => setTimeout(() => r("hung"), 200))]);
    assert.equal(outcome, "done", "flush must return when offline");
    assert.deepEqual(h.writes, [1], "no second write chained after a failure");
    assert.equal(h.saver.dirty, true);
    assert.match(h.log.at(-1)!, /^Not saved: offline/);
  });

  it("stops for good after a conflict or a sign-out", async () => {
    for (const [error, event] of [[new ConflictError(null), "conflict"], [new AuthError(), "auth"]] as const) {
      const h = harness(() => error);
      h.edit();
      await h.tick();
      h.edit(); // queued behind the save that will fail
      h.release.shift()!();
      await h.saver.flush();
      await h.tick();
      assert.deepEqual(h.writes, [1]);
      assert.equal(h.log.at(-1), event);
      assert.equal(h.saver.stopped, true);
      h.edit();
      await h.tick();
      assert.deepEqual(h.writes, [1], "nothing is written after it stopped");
    }
  });
});
