import { useEffect, useRef, useState, type FormEvent } from "react";
import { api, LoggedOut } from "./api";
import { ErrorNote } from "./shared";

export function Login({ onDone }: { onDone: () => void }) {
  const [error, setError] = useState<string | null>(null);
  const [token, setToken] = useState("");
  const usedLink = useRef(false);

  async function login(attempt: Promise<void>, refused: string) {
    setError(null);
    try {
      await attempt;
      onDone();
    } catch (e) {
      setError(e instanceof LoggedOut ? refused : (e as Error).message);
    }
  }

  // "epi app" opens the app with a code that works once.
  useEffect(() => {
    const code = /^#login=(\w+)$/.exec(location.hash)?.[1];
    if (code && !usedLink.current) {
      usedLink.current = true;
      location.replace("#/");
      void login(api.loginWithCode(code), "This link was used already or is too old. Run epi app again.");
    }
  });

  function submit(event: FormEvent) {
    event.preventDefault();
    void login(api.loginWithToken(token.trim()), "This is not the right token.");
  }

  return (
    <main className="login">
      <h1>Log in to Epi</h1>
      <p>Run <code>epi app</code> in a terminal to open this page logged in. Or paste the token from <code>~/.epi/token</code>.</p>
      <form onSubmit={submit}>
        <label>
          Token
          <input type="password" autoComplete="off" value={token} onChange={(e) => setToken(e.target.value)} required />
        </label>
        <ErrorNote text={error} />
        <button>Log in</button>
      </form>
    </main>
  );
}
