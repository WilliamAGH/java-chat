import { assert, beforeEach, describe, expect, it, vi } from "vitest";
import { fireEvent, render } from "@testing-library/svelte";
import { tick } from "svelte";
import { chatSession, resetChatSession } from "./lib/composables/chatSession.svelte";
import { pageMetadataForPath } from "./lib/services/pageMetadata";

type StreamChatFunction = typeof import("./lib/services/chat").streamChat;

const refreshCsrfTokenMock = vi.fn(async () => true);
const streamChatMock = vi.fn<StreamChatFunction>();
const CHAT_CANONICAL_PATH = "/";
const LEARN_CANONICAL_PATH = "/learn";
const PRIVACY_CANONICAL_PATH = "/privacy";
const CONTACT_CANONICAL_PATH = "/contact";

vi.mock("./lib/services/csrf", async () => {
  const actualCsrfService =
    await vi.importActual<typeof import("./lib/services/csrf")>("./lib/services/csrf");
  return {
    ...actualCsrfService,
    refreshCsrfToken: refreshCsrfTokenMock,
  };
});

vi.mock("./lib/services/chat", async () => {
  const actualChatService =
    await vi.importActual<typeof import("./lib/services/chat")>("./lib/services/chat");
  return {
    ...actualChatService,
    streamChat: streamChatMock,
  };
});

function expectCurrentRouteMetadata(expectedCanonicalPath: string): void {
  const expectedPageMetadata = pageMetadataForPath(globalThis.location.pathname);
  const expectedCanonicalUrl = `${globalThis.location.origin}${expectedCanonicalPath}`;

  expect(document.title).toBe(expectedPageMetadata.title);
  expect(
    document.head
      .querySelector<HTMLLinkElement>('link[data-seo="canonical"]')
      ?.getAttribute("href"),
  ).toBe(expectedCanonicalUrl);
  expect(
    document.head
      .querySelector<HTMLMetaElement>('meta[property="og:title"]')
      ?.getAttribute("content"),
  ).toBe(expectedPageMetadata.title);
  expect(
    document.head
      .querySelector<HTMLMetaElement>('meta[property="og:description"]')
      ?.getAttribute("content"),
  ).toBe(expectedPageMetadata.description);
  expect(
    document.head
      .querySelector<HTMLMetaElement>('meta[property="og:url"]')
      ?.getAttribute("content"),
  ).toBe(expectedCanonicalUrl);
  expect(
    document.head
      .querySelector<HTMLMetaElement>('meta[name="twitter:title"]')
      ?.getAttribute("content"),
  ).toBe(expectedPageMetadata.title);
  expect(
    document.head
      .querySelector<HTMLMetaElement>('meta[name="twitter:description"]')
      ?.getAttribute("content"),
  ).toBe(expectedPageMetadata.description);
  expect(
    document.head.querySelector<HTMLScriptElement>("#java-chat-structured-data")?.textContent,
  ).toContain(`"url":"${expectedCanonicalUrl}"`);
}

beforeEach(() => {
  refreshCsrfTokenMock.mockClear();
  streamChatMock.mockReset();
  resetChatSession();
  globalThis.history.replaceState({}, "", "/");
  document.head
    .querySelectorAll(
      'meta[name="description"], link[data-seo="canonical"], meta[property^="og:"], meta[name^="twitter:"], #java-chat-structured-data',
    )
    .forEach((documentMetadata) => documentMetadata.remove());
  document.title = "";
});

describe("App CSRF preflight", () => {
  it("refreshes CSRF token on app mount", async () => {
    const App = (await import("./App.svelte")).default;
    render(App);

    expect(refreshCsrfTokenMock).toHaveBeenCalledTimes(1);
  });
});

describe("App route synchronization", () => {
  it("renders a direct privacy route with canonical metadata", async () => {
    globalThis.history.replaceState({}, "", PRIVACY_CANONICAL_PATH);
    const App = (await import("./App.svelte")).default;
    const application = render(App);

    expect(await application.findByRole("heading", { name: "Privacy Policy" })).toBeInTheDocument();
    expect(application.getByRole("menuitem", { name: "Privacy" })).toHaveAttribute(
      "aria-current",
      "page",
    );
    expect(globalThis.location.pathname).toBe(PRIVACY_CANONICAL_PATH);
    expectCurrentRouteMetadata(PRIVACY_CANONICAL_PATH);
  });

  it("renders a direct contact route with canonical metadata", async () => {
    globalThis.history.replaceState({}, "", CONTACT_CANONICAL_PATH);
    const App = (await import("./App.svelte")).default;
    const application = render(App);

    expect(
      await application.findByRole("heading", { level: 1, name: "Contact" }),
    ).toBeInTheDocument();
    expect(application.getByRole("menuitem", { name: "Contact" })).toHaveAttribute(
      "aria-current",
      "page",
    );
    expect(globalThis.location.pathname).toBe(CONTACT_CANONICAL_PATH);
    expectCurrentRouteMetadata(CONTACT_CANONICAL_PATH);
  });

  it("navigates from the privacy policy to the contact form without a reload", async () => {
    globalThis.history.replaceState({}, "", PRIVACY_CANONICAL_PATH);
    const App = (await import("./App.svelte")).default;
    const application = render(App);

    expect(await application.findByRole("heading", { name: "Privacy Policy" })).toBeInTheDocument();
    const [firstContactFormLink, ...remainingContactFormLinks] = application.getAllByRole("link", {
      name: /contact form/i,
    });
    expect(remainingContactFormLinks.length).toBeGreaterThan(0);
    assert.isDefined(
      firstContactFormLink,
      "Expected the privacy policy to link to the contact form",
    );

    await fireEvent.click(firstContactFormLink);

    expect(
      await application.findByRole("heading", { level: 1, name: "Contact" }),
    ).toBeInTheDocument();
    expect(globalThis.location.pathname).toBe(CONTACT_CANONICAL_PATH);
    expectCurrentRouteMetadata(CONTACT_CANONICAL_PATH);
  });

  it("honors a direct learn route with a trailing slash", async () => {
    globalThis.history.replaceState({}, "", "/learn/");
    const App = (await import("./App.svelte")).default;
    const application = render(App);

    expect(await application.findByRole("heading", { name: "Learn Java" })).toBeInTheDocument();
    expect(application.getByRole("button", { name: "Learn" })).toHaveAttribute(
      "aria-current",
      "page",
    );
    expect(globalThis.location.pathname).toBe("/learn/");
    expectCurrentRouteMetadata(LEARN_CANONICAL_PATH);
  });

  it("preserves a direct guided route while synchronizing its metadata", async () => {
    globalThis.history.replaceState({}, "", "/guided");
    const App = (await import("./App.svelte")).default;
    const application = render(App);

    expect(await application.findByRole("heading", { name: "Learn Java" })).toBeInTheDocument();
    expect(application.getByRole("button", { name: "Learn" })).toHaveAttribute(
      "aria-current",
      "page",
    );
    expect(globalThis.location.pathname).toBe("/guided");
    expectCurrentRouteMetadata(LEARN_CANONICAL_PATH);
  });

  it("recovers an unimplemented direct learn descendant to the canonical learn route", async () => {
    globalThis.history.replaceState({}, "", "/learn/not-a-lesson/extra/");
    const App = (await import("./App.svelte")).default;
    const application = render(App);

    expect(await application.findByRole("heading", { name: "Learn Java" })).toBeInTheDocument();
    expect(application.getByRole("button", { name: "Learn" })).toHaveAttribute(
      "aria-current",
      "page",
    );
    expect(globalThis.location.pathname).toBe(LEARN_CANONICAL_PATH);
    expectCurrentRouteMetadata(LEARN_CANONICAL_PATH);
  });

  it("preserves a direct lesson slug route without recovery", async () => {
    globalThis.history.replaceState({}, "", "/learn/variables-and-types");
    const App = (await import("./App.svelte")).default;
    const application = render(App);

    await tick();

    expect(application.getByRole("button", { name: "Learn" })).toHaveAttribute(
      "aria-current",
      "page",
    );
    expect(globalThis.location.pathname).toBe("/learn/variables-and-types");
    expectCurrentRouteMetadata(LEARN_CANONICAL_PATH);
  });

  it("honors a direct chat alias", async () => {
    globalThis.history.replaceState({}, "", "/chat");
    const App = (await import("./App.svelte")).default;
    const application = render(App);

    await tick();

    expect(application.getByRole("button", { name: "Chat" })).toHaveAttribute(
      "aria-current",
      "page",
    );
    expect(globalThis.location.pathname).toBe("/chat");
    expectCurrentRouteMetadata(CHAT_CANONICAL_PATH);
  });

  it("projects an unknown route to the chat canonical metadata", async () => {
    globalThis.history.replaceState({}, "", "/unknown-route/");
    const App = (await import("./App.svelte")).default;
    const application = render(App);

    await tick();

    expect(application.getByRole("button", { name: "Chat" })).toHaveAttribute(
      "aria-current",
      "page",
    );
    expect(globalThis.location.pathname).toBe("/unknown-route/");
    expectCurrentRouteMetadata(CHAT_CANONICAL_PATH);
  });

  it("synchronizes tab selection, canonical paths, and document metadata", async () => {
    const App = (await import("./App.svelte")).default;
    const application = render(App);

    await fireEvent.click(application.getByRole("button", { name: "Learn" }));
    expect(globalThis.location.pathname).toBe("/learn");
    expectCurrentRouteMetadata(LEARN_CANONICAL_PATH);

    await fireEvent.click(application.getByRole("button", { name: "Chat" }));
    expect(globalThis.location.pathname).toBe("/");
    expectCurrentRouteMetadata(CHAT_CANONICAL_PATH);
  });

  it("rejects a late chat chunk in the native click-to-unmount gap", async () => {
    let emitChatChunk: ((chatChunk: string) => void) | undefined;
    let activeChatStreamSignal: AbortSignal | undefined;
    streamChatMock.mockImplementation(async (_sessionId, _message, onChunk, options) => {
      emitChatChunk = onChunk;
      activeChatStreamSignal = options?.signal;
      if (!activeChatStreamSignal) {
        throw new Error("Expected ChatView to pass an AbortSignal for chat streaming");
      }

      return new Promise<void>((resolve) => {
        activeChatStreamSignal?.addEventListener("abort", () => resolve(), { once: true });
      });
    });

    const App = (await import("./App.svelte")).default;
    const application = render(App);
    const messageInput = application.getByLabelText("Message input");
    if (!(messageInput instanceof HTMLTextAreaElement)) {
      throw new Error("Expected message input element to be a textarea");
    }
    await fireEvent.input(messageInput, {
      target: { value: "Explain Java records" },
    });
    await fireEvent.click(application.getByRole("button", { name: "Send message" }));
    await vi.waitFor(() => expect(streamChatMock).toHaveBeenCalledOnce());

    if (!emitChatChunk) {
      throw new Error("Expected the active chat stream chunk callback to be captured");
    }
    emitChatChunk("## Records");
    await tick();

    application.getByRole("button", { name: "Learn" }).click();
    expect(application.container.querySelector(".chat-view")).not.toBeNull();
    emitChatChunk("\n\n## Late heading");
    await tick();

    expect(activeChatStreamSignal?.aborted).toBe(true);
    expect(
      chatSession.messages.find((chatMessage) => chatMessage.role === "assistant")?.messageText,
    ).toBe("## Records");
    expect(await application.findByRole("heading", { name: "Learn Java" })).toBeInTheDocument();
  });

  it("restores the selected view and metadata when browser history changes", async () => {
    const App = (await import("./App.svelte")).default;
    const application = render(App);

    globalThis.history.replaceState({}, "", "/guided/");
    globalThis.dispatchEvent(new PopStateEvent("popstate"));

    expect(await application.findByRole("button", { name: "Learn" })).toHaveAttribute(
      "aria-current",
      "page",
    );
    expectCurrentRouteMetadata(LEARN_CANONICAL_PATH);

    globalThis.history.replaceState({}, "", "/chat/");
    globalThis.dispatchEvent(new PopStateEvent("popstate"));

    expect(await application.findByRole("button", { name: "Chat" })).toHaveAttribute(
      "aria-current",
      "page",
    );
    expectCurrentRouteMetadata(CHAT_CANONICAL_PATH);
  });

  it("recovers an unimplemented guided descendant on browser history navigation", async () => {
    const App = (await import("./App.svelte")).default;
    const application = render(App);

    globalThis.history.replaceState({}, "", "/guided/not-a-lesson/");
    globalThis.dispatchEvent(new PopStateEvent("popstate"));

    expect(await application.findByRole("heading", { name: "Learn Java" })).toBeInTheDocument();
    expect(application.getByRole("button", { name: "Learn" })).toHaveAttribute(
      "aria-current",
      "page",
    );
    expect(globalThis.location.pathname).toBe(LEARN_CANONICAL_PATH);
    expectCurrentRouteMetadata(LEARN_CANONICAL_PATH);
  });
});
