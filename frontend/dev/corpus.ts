import { createHash } from "node:crypto";
import { open, readFile, realpath } from "node:fs/promises";
import { basename, isAbsolute, relative, resolve, sep } from "node:path";
import { loadEnv, type Connect, type Plugin } from "vite";

type Location = [offset: number, bytes: number, footer: string, sha256: string];
type CorpusIndex = { corpus: string; entries: Record<string, Location> };

const pathPattern = /^\/demo-community-v1\/posts\/lab26-([0-9]+)\/content\.md$/;
const hosts = ["127.0.0.1", "localhost"];
const addresses = new Set(["127.0.0.1", "::1", "::ffff:127.0.0.1"]);
const byteLimit = 2 * 1024 * 1024;

export function corpusMiddleware(index: CorpusIndex): Connect.NextHandleFunction {
  return async (req, res, next) => {
    const match = pathPattern.exec(req.url?.split("?", 1)[0] ?? "");
    if (!match) return next();

    const finish = (status: number) => {
      res.statusCode = status;
      res.end();
    };
    const { localPort, remoteAddress } = req.socket;
    const trustedHosts = hosts.map(host => host + ":" + localPort);
    const { host, origin } = req.headers;
    if (!addresses.has(remoteAddress ?? "") || !trustedHosts.includes(host ?? "") ||
        (origin && !trustedHosts.some(item => origin === "http://" + item))) return finish(403);
    if (origin) res.setHeader("Access-Control-Allow-Origin", origin);
    res.setHeader("Vary", "Origin");
    if (req.method !== "GET" && req.method !== "HEAD") {
      res.setHeader("Allow", "GET, HEAD");
      return finish(405);
    }

    const id = match[1];
    if (!Object.hasOwn(index.entries, id)) return finish(404);
    const [offset, bytes, footer, sha256] = index.entries[id];

    try {
      const file = await open(index.corpus, "r");
      const line = Buffer.alloc(bytes);
      try {
        let read = 0;
        while (read < bytes) {
          const { bytesRead } = await file.read(line, read, bytes - read, offset + read);
          if (!bytesRead) return finish(503);
          read += bytesRead;
        }
      } finally {
        await file.close();
      }
      const { body } = JSON.parse(line.toString("utf8"));
      if (typeof body !== "string") return finish(503);
      const markdown = Buffer.from(body + footer, "utf8");
      if (markdown.length > byteLimit || createHash("sha256").update(markdown).digest("hex") !== sha256) {
        return finish(503);
      }

      res.setHeader("Content-Type", "text/markdown; charset=utf-8");
      res.setHeader("Content-Length", markdown.length);
      res.setHeader("X-Content-Type-Options", "nosniff");
      res.setHeader("Cache-Control", "no-store");
      res.end(req.method === "GET" ? markdown : undefined);
    } catch {
      return finish(503);
    }
  };
}

function inside(path: string, dir: string) {
  const child = relative(dir, path);
  return child === "" || (!child.startsWith(".." + sep) && child !== ".." && !isAbsolute(child));
}

function validLocation(entry: unknown): entry is Location {
  if (!Array.isArray(entry) || entry.length !== 4) return false;
  const [offset, bytes, footer, hash] = entry;
  return Number.isSafeInteger(offset) && offset >= 0 && Number.isSafeInteger(bytes) &&
    bytes > 0 && bytes <= byteLimit && Number.isSafeInteger(offset + bytes) &&
    typeof footer === "string" && typeof hash === "string" && /^[0-9a-f]{64}$/.test(hash);
}

export function corpusPlugin(): Plugin {
  let index: CorpusIndex | undefined;
  return {
    name: "zhiguang-local-corpus",
    apply: "serve",
    async config(config, { mode, isPreview }) {
      if (mode !== "development" || isPreview) return;
      const root = config.root ?? process.cwd();
      const indexPath = loadEnv(mode, root, "ZG_CORPUS_").ZG_CORPUS_INDEX_FILE;
      if (!indexPath) return;
      if (!isAbsolute(indexPath)) throw new Error("ZG_CORPUS_INDEX_FILE needs an absolute path.");
      const actualIndex = await realpath(indexPath);
      const parsed = JSON.parse(await readFile(actualIndex, "utf8"));
      if (typeof parsed?.corpus !== "string" || !isAbsolute(parsed.corpus) ||
          !parsed.entries || typeof parsed.entries !== "object" || Array.isArray(parsed.entries) ||
          !Object.entries(parsed.entries).every(([id, entry]) => /^[0-9]+$/.test(id) && validLocation(entry))) {
        throw new Error("Invalid local corpus index.");
      }
      const actualCorpus = await realpath(parsed.corpus);
      if (config.publicDir !== false) {
        const publicDir = resolve(root, config.publicDir ?? "public");
        const actualPublic = await realpath(publicDir).catch(() => publicDir);
        if ([indexPath, actualIndex, parsed.corpus, actualCorpus].some(path => inside(path, actualPublic))) {
          throw new Error("Store the local corpus and its index outside Vite publicDir.");
        }
      }
      index = { corpus: actualCorpus, entries: parsed.entries };
      // Reserve input file names even when their directory is inside a Vite allow path.
      const names = [indexPath, actualIndex, parsed.corpus, actualCorpus].map(path => basename(path));
      if (names.some(name => /[^\p{L}\p{N}._ -]/u.test(name))) {
        throw new Error("Unsupported file name in the local corpus configuration.");
      }
      return { server: { fs: { deny: [
        ...(!config.server?.fs?.deny ? [".env", ".env.*", "*.{crt,pem}", "**/.git/**"] : []),
        ...new Set(names.map(name => "**/" + name)),
      ] } } };
    },
    configureServer(server) {
      if (index) server.middlewares.use(corpusMiddleware(index));
    },
  };
}
