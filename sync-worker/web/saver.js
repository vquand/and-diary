// When the day editor saves. `write()` sends the page as it is now; this decides when to call it,
// so that no change is lost and a failing network never makes it loop.

export class AuthError extends Error {}

export class ConflictError extends Error {
  constructor(day) {
    super("The page changed on another device");
    this.day = day;
  }
}

/**
 * write(): saves the current page; throws AuthError (signed out), ConflictError (another device
 * changed the page) or any other error (try again later).
 * onStatus(text), onAuth(), onConflict(day): what the page shows and does.
 */
export function createSaver({ write, onStatus, onAuth, onConflict, delayMs = 800 }) {
  let timer = 0;
  let saving = null; // the save in flight
  let pending = false; // a change arrived while saving
  let stopped = false; // after a sign-out or conflict nothing is saved again
  let failed = false; // the last save failed
  let version = 0; // bumped by every change
  let savedVersion = 0; // the version the server has

  function halt() {
    stopped = true;
    pending = false;
    clearTimeout(timer);
  }

  function save() {
    if (stopped) return Promise.resolve();
    if (saving) {
      pending = true;
      return saving;
    }
    saving = (async () => {
      const snapVersion = version;
      if (snapVersion === savedVersion) return;
      failed = false;
      onStatus("Saving…");
      try {
        await write();
        savedVersion = snapVersion;
        onStatus(savedVersion === version ? "Saved" : "Unsaved changes");
      } catch (error) {
        if (error instanceof AuthError || error instanceof ConflictError) {
          halt();
          return error instanceof AuthError ? onAuth() : onConflict(error.day);
        }
        failed = true;
        onStatus(`Not saved: ${error.message}`);
      } finally {
        // After a failure the next change (or flush) tries again; chaining here could loop forever offline.
        const again = pending && !stopped && !failed;
        saving = null;
        pending = false;
        if (again) save();
      }
    })();
    return saving;
  }

  return {
    /** A change was made: save it shortly. */
    changed() {
      version++;
      clearTimeout(timer);
      onStatus("Unsaved changes");
      timer = setTimeout(save, delayMs);
    },
    /** Saves every change now; resolves when the server has them all, or a save failed. */
    async flush() {
      clearTimeout(timer);
      while (!stopped && savedVersion < version) {
        await (saving ?? save()); // an in-flight save first, then one with every later change
        if (failed) break;
      }
    },
    /** Never saves again (signed out, or the page is shown again from another device). */
    halt,
    get stopped() {
      return stopped;
    },
    /** True while some change is not on the server. */
    get dirty() {
      return savedVersion < version;
    },
  };
}
