import { handleSyncRequest, type BlobStore, type SqlDb } from "./sync.ts";

export interface WorkerEnv {
  DB: D1Database;
  MEDIA: R2Bucket;
  SYNC_TOKEN?: string;
}

function d1Adapter(db: D1Database): SqlDb {
  return {
    async get<T>(sql: string, params: readonly unknown[] = []): Promise<T | null> {
      const row = await db.prepare(sql).bind(...params).first<T>();
      return row ?? null;
    },
    async all<T>(sql: string, params: readonly unknown[] = []): Promise<T[]> {
      const res = await db.prepare(sql).bind(...params).all<T>();
      return res.results;
    },
    async run(sql: string, params: readonly unknown[] = []): Promise<number> {
      const res = await db.prepare(sql).bind(...params).run();
      return res.meta.changes;
    },
  };
}

function r2Adapter(bucket: R2Bucket): BlobStore {
  return {
    async get(key: string) {
      const obj = await bucket.get(key);
      if (!obj) return null;
      return {
        body: obj.body,
        size: obj.size,
        contentType: obj.httpMetadata?.contentType,
      };
    },
    async put(key: string, value, options) {
      const obj = await bucket.put(key, value, {
        httpMetadata: options?.contentType
          ? { contentType: options.contentType }
          : undefined,
        sha256: options?.sha256,
      });
      return { size: obj?.size ?? 0 };
    },
    async delete(key: string) {
      await bucket.delete(key);
    },
  };
}

export default {
  async fetch(request: Request, env: WorkerEnv): Promise<Response> {
    const url = new URL(request.url);
    try {
      const response = await handleSyncRequest(request, {
        db: d1Adapter(env.DB),
        blobs: r2Adapter(env.MEDIA),
        syncToken: env.SYNC_TOKEN,
      });
      console.log(
        JSON.stringify({
          message: "sync_request",
          method: request.method,
          path: url.pathname,
          status: response.status,
        }),
      );
      return response;
    } catch (error) {
      const message = error instanceof Error ? error.message : "Unknown error";
      console.error(
        JSON.stringify({
          message: "sync_error",
          method: request.method,
          path: url.pathname,
          error: message,
        }),
      );
      return new Response(JSON.stringify({ error: "Internal server error" }), {
        status: 500,
        headers: {
          "Content-Type": "application/json; charset=utf-8",
          "Cache-Control": "no-store",
        },
      });
    }
  },
} satisfies ExportedHandler<WorkerEnv>;
