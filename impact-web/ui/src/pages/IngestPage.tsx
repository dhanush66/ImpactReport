import { FormEvent, KeyboardEvent, useEffect, useMemo, useRef, useState } from "react";
import { Link, useNavigate } from "react-router-dom";
import { api, type GitBranch, type GitConfig, type IngestRequest } from "../api/client";
import { Spinner } from "../components/Spinner";

const GIT_CONFIG_PATH = "/settings/git?next=" + encodeURIComponent("/ingest");

/**
 * P10/P9.8 — Ingest page. Mirrors the CLI `impact ingest` flags as a form, then
 * kicks off an async job via POST /api/v1/ingest. On success, navigates to the
 * job detail page so the user can watch the log stream live over WebSocket.
 */
export function IngestPage() {
  const nav = useNavigate();
  const [srcRoot, setSrcRoot]       = useState("");
  const [repoId,  setRepoId]        = useState("");
  const [commit,  setCommit]        = useState("HEAD");
  const [sourceType, setSourceType] = useState<"local" | "git">("local");
  const [branch,      setBranch]      = useState("");
  const [sha,         setSha]         = useState("");
  const [gitCfg,      setGitCfg]      = useState<GitConfig | null>(null);
  const [gitCfgErr,   setGitCfgErr]   = useState<string | null>(null);
  const [branches,    setBranches]    = useState<GitBranch[] | null>(null);
  const [branchesBusy, setBranchesBusy] = useState(false);
  const [branchesErr, setBranchesErr] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const [err,  setErr]  = useState<string | null>(null);

  // Git mode: load the saved config the first time it's selected, then its branches.
  useEffect(() => {
    if (sourceType !== "git" || gitCfg) return;
    api.gitConfig()
      .then((c) => { setGitCfg(c); setGitCfgErr(null); if (c.configured) loadBranches(false); })
      .catch((e) => setGitCfgErr((e as Error).message));
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [sourceType]);

  async function loadBranches(refresh: boolean) {
    setBranchesBusy(true); setBranchesErr(null);
    try {
      const r = await api.gitBranches(refresh);
      setBranches(r.branches);
      if (branch && !r.branches.some((b) => b.name === branch)) setBranch("");
    } catch (e) {
      setBranchesErr((e as Error).message);
    } finally {
      setBranchesBusy(false);
    }
  }

  async function onSubmit(e: FormEvent<HTMLFormElement>) {
    e.preventDefault();
    setErr(null); setBusy(true);
    try {
      const body: IngestRequest = sourceType === "git"
        ? {
            sourceType: "git",
            branch,
            sha: sha.trim() || undefined,
            commit: commit || "HEAD",
            repoId: repoId || undefined,
          }
        : {
            sourceType: "local",
            srcRoot,
            commit: commit || "HEAD",
            repoId: repoId || undefined,
          };
      const r = await api.startIngest(body);
      // Navigate to the job detail page → live WS-tailed log
      nav(`/jobs/${r.jobId}`);
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      setBusy(false);
    }
  }

  return (
    <div className="space-y-6">
      <header>
        <h2 className="text-lg font-semibold text-slate-900">Ingest a repository</h2>
        <p className="text-sm text-slate-500">
          Parses a source tree into the Neo4j call-graph. Runs as a background job —
          you'll be sent to its live log on submit.
        </p>
      </header>

      <form onSubmit={onSubmit} className="rounded-lg border border-slate-200 bg-white p-4 space-y-4 max-w-2xl">

        {/* ── Primary repo ── */}
        <section className="space-y-3">
          <h3 className="text-sm font-semibold text-slate-700">Primary repo</h3>
          <div className="inline-flex rounded border border-slate-300 overflow-hidden text-sm" role="radiogroup">
            {([["local", "Local folder"], ["git", "Zoho git repository"]] as const).map(([v, label]) => (
              <button
                key={v} type="button" role="radio" aria-checked={sourceType === v}
                onClick={() => setSourceType(v)}
                className={"px-3 py-1.5 " + (sourceType === v
                  ? "bg-slate-900 text-white"
                  : "bg-white text-slate-700 hover:bg-slate-50")}
              >
                {label}
              </button>
            ))}
          </div>

          {sourceType === "git" ? (
            gitCfgErr ? (
              <div className="text-sm text-red-700 bg-red-50 border border-red-200 rounded px-3 py-2">
                Could not load the git configuration: {gitCfgErr}
              </div>
            ) : !gitCfg ? (
              <div className="flex items-center gap-2 text-sm text-slate-600"><Spinner /> Loading git configuration…</div>
            ) : !gitCfg.configured ? (
              <div className="rounded border border-amber-200 bg-amber-50 px-4 py-3 space-y-2">
                <p className="text-sm font-medium text-amber-900">Git credentials are not configured</p>
                <p className="text-sm text-amber-800">
                  To ingest from the Zoho git repository, first save your username and personal access token on
                  the Git configuration page. Its branches will then be listed here.
                </p>
                <button
                  type="button" onClick={() => nav(GIT_CONFIG_PATH)}
                  className="inline-flex items-center bg-amber-600 text-white rounded px-3 py-1.5 text-sm font-medium hover:bg-amber-700"
                >
                  Configure git credentials →
                </button>
              </div>
            ) : (
              <>
                <div className="text-sm text-slate-600 bg-slate-50 border border-slate-200 rounded px-3 py-2 flex items-center gap-3">
                  <span className="font-mono truncate" title={gitCfg.url}>{gitCfg.url}</span>
                  <span className="text-slate-400">as</span>
                  <span className="font-medium">{gitCfg.username}</span>
                  <Link to={GIT_CONFIG_PATH} className="ml-auto shrink-0 text-slate-500 underline hover:text-slate-900">Change</Link>
                </div>
                {branchesErr ? (
                  <div className="text-sm text-red-700 bg-red-50 border border-red-200 rounded px-3 py-2 space-y-1">
                    <p>{branchesErr}</p>
                    <p>
                      If the token has expired or been revoked, <Link to={GIT_CONFIG_PATH} className="underline">update the
                      git configuration</Link>, or{" "}
                      <button type="button" onClick={() => loadBranches(true)} className="underline">try again</button>.
                    </p>
                  </div>
                ) : (
                  <div className="grid grid-cols-2 gap-3">
                    <BranchPicker
                      branches={branches} loading={branchesBusy}
                      value={branch} onChange={setBranch}
                      onRefresh={() => loadBranches(true)}
                    />
                    <TextField label="Commit SHA (optional)" value={sha} onChange={setSha}
                               placeholder="empty = latest on branch" />
                  </div>
                )}
                <p className="text-xs text-slate-500 -mt-2">
                  The server clones the branch into its <code>git-sources/&lt;repo ID&gt;</code> folder (first run
                  only; later runs just fetch) and checks out the SHA, or the branch tip if none is given.
                </p>
              </>
            )
          ) : (
          <>
          <TextField
            label="Repository root *"
            value={srcRoot} onChange={setSrcRoot}
            placeholder="C:\proj\my-product   (the top-level dir; sub-modules auto-detected)"
            required
          />
          <p className="text-xs text-slate-500 -mt-2">
            Point at the repository's top directory. The tool auto-detects every Java source sub-module
            (<code>source/java</code>, <code>source/java_source</code>, <code>src/main/java</code>,
            <code>web/&lt;app&gt;/src</code>) and ingests them all under one repo ID — you don't need to
            register sub-modules as separate dependencies.
          </p>
          </>
          )}
          <div className="grid grid-cols-2 gap-3">
            <TextField label="Repo ID *"                       value={repoId}  onChange={setRepoId}  placeholder="adsm" required />
            <TextField label={sourceType === "git" ? "Snapshot label (default HEAD)" : "Commit / tag (default HEAD)"}
                       value={commit}  onChange={setCommit}  placeholder="HEAD" />
          </div>
        </section>

        {err && (
          <div className="text-sm text-red-700 bg-red-50 border border-red-200 rounded px-3 py-2">{err}</div>
        )}

        <button
          type="submit"
          disabled={busy || !repoId || (sourceType === "git"
            ? !gitCfg?.configured || !branch
            : !srcRoot)}
          className="inline-flex items-center gap-2 bg-slate-900 text-white rounded px-4 py-2 text-sm font-medium hover:bg-slate-800 disabled:opacity-50"
        >
          {busy && <Spinner className="text-white" />}
          {busy ? "Submitting…" : "Start ingest"}
        </button>
        {busy && (
          <div className="flex items-center gap-2 text-sm text-slate-600 bg-slate-50 border border-slate-200 rounded px-3 py-2">
            <Spinner className="text-slate-700" />
            <span>Creating job… you'll be redirected to its live log once the server confirms.</span>
          </div>
        )}
        <p className="text-xs text-slate-500">
          Submitting creates a background job. You'll be redirected to its live log; the page is safe
          to close, the job keeps running.
        </p>
      </form>
    </div>
  );
}

function TextField({ label, value, onChange, placeholder, required, type, autoComplete }: {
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

/**
 * Searchable branch dropdown. Typing filters (case-insensitive substring); only a branch
 * picked from the list counts as selected. Long lists are capped — keep typing to narrow.
 */
function BranchPicker({ branches, loading, value, onChange, onRefresh }: {
  branches: GitBranch[] | null; loading: boolean;
  value: string; onChange: (v: string) => void; onRefresh: () => void;
}) {
  const MAX_SHOWN = 100;
  const [query, setQuery] = useState(value);
  const [open, setOpen] = useState(false);
  const [active, setActive] = useState(0);
  const listRef = useRef<HTMLUListElement>(null);

  useEffect(() => { setQuery(value); }, [value]);

  const matches = useMemo(() => {
    const all = branches ?? [];
    const q = query.trim().toLowerCase();
    // Showing the selected value in the box shouldn't hide the other branches.
    if (!q || q === value.toLowerCase()) return all;
    return all.filter((b) => b.name.toLowerCase().includes(q));
  }, [branches, query, value]);
  const shown = matches.slice(0, MAX_SHOWN);

  useEffect(() => {
    listRef.current?.children[active]?.scrollIntoView({ block: "nearest" });
  }, [active]);

  function pick(b: GitBranch) {
    onChange(b.name);
    setQuery(b.name);
    setOpen(false);
  }

  function onKeyDown(e: KeyboardEvent<HTMLInputElement>) {
    if (e.key === "ArrowDown") { e.preventDefault(); setOpen(true); setActive((i) => Math.min(i + 1, shown.length - 1)); }
    else if (e.key === "ArrowUp") { e.preventDefault(); setActive((i) => Math.max(i - 1, 0)); }
    else if (e.key === "Enter" && open) { e.preventDefault(); if (shown[active]) pick(shown[active]); }
    else if (e.key === "Escape") { setOpen(false); setQuery(value); }
  }

  const selected = branches?.find((b) => b.name === value);

  return (
    <div className="block text-sm relative">
      <div className="flex items-center justify-between">
        <span className="text-slate-700">Branch *</span>
        <button
          type="button" onClick={onRefresh} disabled={loading}
          className="text-xs text-slate-500 hover:text-slate-900 disabled:opacity-50"
          title="Fetch the branch list again"
        >
          {loading ? "Loading…" : "↻ Refresh"}
        </button>
      </div>
      <input
        className="mt-1 block w-full rounded border border-slate-300 px-3 py-2 text-sm font-mono"
        role="combobox" aria-expanded={open} aria-autocomplete="list"
        value={query}
        placeholder={loading && !branches ? "Loading branches…" : `Search ${branches?.length ?? 0} branches`}
        disabled={!branches}
        onChange={(e) => { setQuery(e.target.value); setOpen(true); setActive(0); if (value) onChange(""); }}
        onFocus={(e) => { e.target.select(); setOpen(true); }}
        onBlur={() => { setOpen(false); setQuery(value); }}
        onKeyDown={onKeyDown}
      />
      {selected && !open && (
        <p className="mt-1 text-xs text-slate-500 font-mono">tip {selected.sha.slice(0, 12)}</p>
      )}
      {open && branches && (
        <ul
          ref={listRef} role="listbox"
          className="absolute z-10 mt-1 w-full max-h-64 overflow-auto rounded border border-slate-200 bg-white shadow-lg"
        >
          {shown.length === 0 && <li className="px-3 py-2 text-slate-500">No branch matches &ldquo;{query}&rdquo;</li>}
          {shown.map((b, i) => (
            <li
              key={b.name} role="option" aria-selected={b.name === value}
              // mousedown, not click: fires before the input's blur closes the list
              onMouseDown={(e) => { e.preventDefault(); pick(b); }}
              onMouseEnter={() => setActive(i)}
              className={"px-3 py-1.5 cursor-pointer flex items-center gap-2 " + (i === active ? "bg-slate-100" : "")}
            >
              <span className="font-mono truncate">{b.name}</span>
              <span className="ml-auto text-xs text-slate-400 font-mono">{b.sha.slice(0, 7)}</span>
            </li>
          ))}
          {matches.length > MAX_SHOWN && (
            <li className="px-3 py-1.5 text-xs text-slate-500 border-t border-slate-100">
              {matches.length - MAX_SHOWN} more — keep typing to narrow down
            </li>
          )}
        </ul>
      )}
    </div>
  );
}
