import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";

const { streamSseMock, streamSseGetMock } = vi.hoisted(() => {
  return {
    streamSseMock: vi.fn<typeof import("./sse").streamSse>(),
    streamSseGetMock: vi.fn<typeof import("./sse").streamSseGet>(),
  };
});

vi.mock("./sse", () => {
  return { streamSse: streamSseMock, streamSseGet: streamSseGetMock };
});

import {
  fetchGuidedLessonCitations,
  fetchTOC,
  streamGuidedChat,
  streamLessonContent,
  type GuidedLessonContentCallbacks,
  type GuidedStreamCallbacks,
} from "./guided";

describe("streamGuidedChat", () => {
  beforeEach(() => {
    streamSseMock.mockReset();
    streamSseGetMock.mockReset();
  });

  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it("validates the projected guided lesson source-scope contract", async () => {
    const guidedLesson = {
      slug: "intro",
      title: "Introduction",
      summary: "Start learning the topic.",
      keywords: ["topic"],
      technology: "Example technology",
      docSet: ["official-source"],
    };
    vi.stubGlobal(
      "fetch",
      vi.fn<typeof fetch>().mockResolvedValue(
        new Response(JSON.stringify([guidedLesson]), {
          status: 200,
          statusText: "OK",
        }),
      ),
    );

    await expect(fetchTOC()).resolves.toEqual([guidedLesson]);
  });

  it("rejects guided lessons that omit their official source scope", async () => {
    vi.stubGlobal(
      "fetch",
      vi.fn<typeof fetch>().mockResolvedValue(
        new Response(
          JSON.stringify([
            {
              slug: "intro",
              title: "Introduction",
              summary: "Start learning Java.",
              keywords: ["Java"],
            },
          ]),
          { status: 200, statusText: "OK" },
        ),
      ),
    );

    await expect(fetchTOC()).rejects.toThrow("Failed to fetch TOC");
  });

  it("forwards the caller-owned cancellation signal to guided citation fetches", async () => {
    const citationAbortController = new AbortController();
    const fetchMock = vi.fn<typeof fetch>().mockResolvedValue(
      new Response(JSON.stringify([{ url: "https://example.com/source", title: "Source" }]), {
        status: 200,
        statusText: "OK",
      }),
    );
    vi.stubGlobal("fetch", fetchMock);

    await expect(
      fetchGuidedLessonCitations("intro", { signal: citationAbortController.signal }),
    ).resolves.toEqual({
      success: true,
      citations: [{ url: "https://example.com/source", title: "Source" }],
    });

    expect(fetchMock).toHaveBeenCalledWith("/api/guided/citations?slug=intro", {
      signal: citationAbortController.signal,
    });
  });

  it("surfaces a recoverable stream failure without replaying the POST", async () => {
    const streamFailure = new Error("OverflowException: malformed response frame");
    const streamError = {
      message: streamFailure.message,
      details: "Malformed response frame at byte 512",
    };
    streamSseMock.mockImplementationOnce(async (_url, _body, callbacks) => {
      callbacks.onError?.(streamError);
      throw streamFailure;
    });

    const onChunk = vi.fn<GuidedStreamCallbacks["onChunk"]>();
    const onStatus = vi.fn<NonNullable<GuidedStreamCallbacks["onStatus"]>>();
    const onError = vi.fn<NonNullable<GuidedStreamCallbacks["onError"]>>();
    const onCitations = vi.fn<NonNullable<GuidedStreamCallbacks["onCitations"]>>();
    const streamAbortController = new AbortController();

    await expect(
      streamGuidedChat("guided-session-1", "intro", "Teach me streams", {
        onChunk,
        onStatus,
        onError,
        onCitations,
        signal: streamAbortController.signal,
      }),
    ).rejects.toBe(streamFailure);

    expect(streamSseMock).toHaveBeenCalledTimes(1);
    expect(streamSseMock).toHaveBeenCalledWith(
      "/api/guided/stream",
      { sessionId: "guided-session-1", slug: "intro", latest: "Teach me streams" },
      expect.objectContaining({
        onText: onChunk,
        onStatus,
        onError,
        onCitations,
      }),
      "guided.ts",
      { signal: streamAbortController.signal },
    );
    expect(onStatus).not.toHaveBeenCalled();
    expect(onChunk).not.toHaveBeenCalled();
    expect(onError).toHaveBeenCalledWith(streamError);
  });

  it("does not retry for non-recoverable rate-limit errors", async () => {
    streamSseMock.mockImplementationOnce(async (_url, _body, callbacks) => {
      callbacks.onError?.({ message: "429 rate limit exceeded" });
      throw new Error("429 rate limit exceeded");
    });

    const onChunk = vi.fn<GuidedStreamCallbacks["onChunk"]>();
    const onStatus = vi.fn<NonNullable<GuidedStreamCallbacks["onStatus"]>>();
    const onError = vi.fn<NonNullable<GuidedStreamCallbacks["onError"]>>();
    const onCitations = vi.fn<NonNullable<GuidedStreamCallbacks["onCitations"]>>();

    await expect(
      streamGuidedChat("guided-session-2", "intro", "Teach me streams", {
        onChunk,
        onStatus,
        onError,
        onCitations,
      }),
    ).rejects.toThrow("429 rate limit exceeded");

    expect(streamSseMock).toHaveBeenCalledTimes(1);
    expect(onStatus).not.toHaveBeenCalledWith(
      expect.objectContaining({
        message: "Temporary stream issue detected",
      }),
    );
    expect(onError).toHaveBeenNthCalledWith(1, { message: "429 rate limit exceeded" });
  });

  it("forwards a terminal non-retryable provider failure without replaying the POST", async () => {
    const streamError = {
      message: "Streaming error",
      details: "The response stream encountered an error. Please try again.",
      code: "stream.provider.fatal-error",
      retryable: false,
      stage: "stream",
    };
    streamSseMock.mockImplementationOnce(async (_url, _body, callbacks) => {
      callbacks.onError?.(streamError);
      throw new Error(streamError.message);
    });

    const onChunk = vi.fn<GuidedStreamCallbacks["onChunk"]>();
    const onStatus = vi.fn<NonNullable<GuidedStreamCallbacks["onStatus"]>>();
    const onError = vi.fn<NonNullable<GuidedStreamCallbacks["onError"]>>();
    const onCitations = vi.fn<NonNullable<GuidedStreamCallbacks["onCitations"]>>();

    await expect(
      streamGuidedChat("guided-session-3", "intro", "Teach me streams", {
        onChunk,
        onStatus,
        onError,
        onCitations,
      }),
    ).rejects.toThrow(streamError.message);

    expect(streamSseMock).toHaveBeenCalledTimes(1);
    expect(onStatus).not.toHaveBeenCalled();
    expect(onError).toHaveBeenCalledWith(streamError);
  });

  it("forwards the selected provider event", async () => {
    const selectedProvider = { provider: "OpenAI" };
    streamSseMock.mockImplementationOnce(async (_url, _body, callbacks) => {
      callbacks.onProvider?.(selectedProvider);
    });
    const onProvider = vi.fn<NonNullable<GuidedStreamCallbacks["onProvider"]>>();

    await streamGuidedChat("session-provider", "records", "Explain records", {
      onChunk: vi.fn<GuidedStreamCallbacks["onChunk"]>(),
      onProvider,
    });

    expect(onProvider).toHaveBeenCalledOnce();
    expect(onProvider).toHaveBeenCalledWith(selectedProvider);
  });

  it("streams lesson content from the guided content stream endpoint", async () => {
    streamSseGetMock.mockImplementationOnce(async (_url, callbacks) => {
      callbacks.onText("# Lesson");
    });

    const onChunk = vi.fn<GuidedLessonContentCallbacks["onChunk"]>();
    const onStatus = vi.fn<NonNullable<GuidedLessonContentCallbacks["onStatus"]>>();
    const onError = vi.fn<NonNullable<GuidedLessonContentCallbacks["onError"]>>();

    await expect(
      streamLessonContent("intro", {
        onChunk,
        onStatus,
        onError,
      }),
    ).resolves.toBeUndefined();

    const textCallbackMatcher: unknown = expect.any(Function);
    expect(streamSseGetMock).toHaveBeenCalledWith(
      "/api/guided/content/stream?slug=intro",
      expect.objectContaining({
        onText: textCallbackMatcher,
        onStatus,
        onError,
      }),
      "guided.lesson-content.ts",
      { signal: undefined },
    );
    expect(onChunk).toHaveBeenCalledWith("# Lesson");
  });
});
