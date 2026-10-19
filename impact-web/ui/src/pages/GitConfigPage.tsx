import { FormEvent, useEffect, useState } from "react";
import { Link, useSearchParams } from "react-router-dom";
import { api, type GitConfig } from "../api/client";
import { Spinner } from "../components/Spinner";

/**
 * Git configuration — repository URL + username + personal access token used by
 * "Zoho git repository" ingests. Saved server-side after the server verifies them
 * against the repo; the token is never sent back to the browser.
 *
 * `?next=/ingest` or `?next=/analyze` (set by those pages' "Configure" links) adds a link back.
 */
export function GitConfigPage() {
  const [params] = useSearchParams();
  const next = params.get("next");
  const nextLabel = next?.startsWith("/analyze") ? "Analyze" : "Ingest";

  const [cfg, setCfg] = useState<GitConfig | null>(null);
  const [url, setUrl] = useState("");
  const [username, setUsername] = useState("");
  const [token, setToken] = useState("");
  const [loading, setLoading] = useState(true);
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState<string | null>(null);
  const [saved, setSaved] = useState<string | null>(null);

  useEffect(() => {
    api.gitConfig()
      .then((c) => {
        setCfg(c);
        setUrl(c.url ?? c.defaultUrl);
        setUsername(c.username ?? "");
      })
      .catch((e) => setErr((e as Error).message))
      .finally(() => setLoading(false));
  }, []);

  async function onSave(e: FormEvent<HTMLFormElement>) {
    e.preventDefault();
    setErr(null); setSaved(null); setBusy(true);
    try {
      const c = await api.saveGitConfig({ url: url.trim(), username: username.trim(), token: token || undefined });
      setCfg(c);
      setToken("");
      setSaved(`Saved. Connected to the repository and found ${c.branchCount ?? 0} branches.`);
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      setBusy(false);
    }
  }

  async function onRemove() {
    if (!window.confirm("Remove the saved git credentials? Git ingests won't work until new ones are saved.")) return;
    setErr(null); setSaved(null); setBusy(true);
    try {
      const c = await api.clearGitConfig();
      setCfg(c);
      setUrl(c.defaultUrl);
      setUsername("");
      setToken("");
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      setBusy(false);
    }
  }

  const configured = !!cfg?.configured;

  return (
    <div className="space-y-6">
      <header>
        <h2 className="text-lg font-semibold text-slate-900">Git configuration</h2>
        <p className="text-sm text-slate-500">
          Credentials for ingesting straight from the Zoho git repository. The server checks them against the
          repository before saving, and the Ingest page then lists that repository's branches.
        </p>
      </header>

      {loading ? (
        <div className="flex items-center gap-2 text-sm text-slate-600"><Spinner /> Loading…</div>
      ) : (
        <form onSubmit={onSave} className="rounded-lg border border-slate-200 bg-white p-4 space-y-4 max-w-2xl">
          <div className={"text-sm rounded px-3 py-2 border " + (configured
            ? "text-emerald-800 bg-emerald-50 border-emerald-200"
            : "text-amber-800 bg-amber-50 border-amber-200")}>
            {configured
              ? <>Configured for <b>{cfg?.username}</b>{cfg?.savedAt && <> · saved {new Date(cfg.savedAt).toLocaleString()}</>}</>
              : "Not configured yet."}
          </div>

          <Field label="Repository URL *" value={url} onChange={setUrl} placeholder={cfg?.defaultUrl} required />
          <div className="grid grid-cols-2 gap-3">
            <Field label="Username *" value={username} onChange={setUsername} autoComplete="username" required />
            <Field
              label={configured ? "Personal access token" : "Personal access token *"}
              value={token} onChange={setToken} type="password" autoComplete="new-password"
              placeholder={configured ? "saved — leave empty to keep it" : ""}
              required={!configured}
            />
          </div>
          <p className="text-xs text-slate-500 -mt-2">
            The token is stored on the server (in the server user's profile) and is never shown again.
          </p>

          {err && <div className="text-sm text-red-700 bg-red-50 border border-red-200 rounded px-3 py-2">{err}</div>}
          {saved && (
            <div className="text-sm text-emerald-800 bg-emerald-50 border border-emerald-200 rounded px-3 py-2 flex items-center gap-3">
              <span>{saved}</span>
              {next && (
                <Link to={next} className="ml-auto font-medium underline hover:no-underline">Continue to {nextLabel} →</Link>
              )}
            </div>
          )}

          <div className="flex items-center gap-3">
            <button
              type="submit"
              disabled={busy || !url.trim() || !username.trim() || (!configured && !token)}
              className="inline-flex items-center gap-2 bg-slate-900 text-white rounded px-4 py-2 text-sm font-medium hover:bg-slate-800 disabled:opacity-50"
            >
              {busy && <Spinner className="text-white" />}
              {busy ? "Checking…" : "Test & save"}
            </button>
            {configured && (
              <button
                type="button" onClick={onRemove} disabled={busy}
                className="text-sm text-red-700 hover:text-red-900 disabled:opacity-50"
              >
                Remove credentials
              </button>
            )}
            {next && !saved && (
              <Link to={next} className="ml-auto text-sm text-slate-500 hover:text-slate-900">Back to {nextLabel}</Link>
            )}
          </div>
        </form>
      )}
    </div>
  );
}

function Field({ label, value, onChange, placeholder, required, type, autoComplete }: {
  label: string; value: string; onChange: (v: string) => void;
  placeholder?: string; required?: boolean; type?: string; autoComplete?: string;
}) {
  return (
    <label className="block text-sm">
      <span className="text-slate-700">{label}</span>
      <input
        className="mt-1 block w-full rounded border border-slate-300 px-3 py-2 text-sm font-mono"
        type={type ?? "text"}
        autoComplete={autoComplete}
        value={value}
        onChange={(e) => onChange(e.target.value)}
        placeholder={placeholder}
        required={required}
      />
    </label>
  );
}
