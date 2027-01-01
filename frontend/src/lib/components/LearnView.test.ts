import { describe, it, expect, vi, beforeEach, afterEach, assert } from "vitest";
import { render, fireEvent } from "@testing-library/svelte";
import { tick } from "svelte";
import { createCitationPartialFailureStatusFixture } from "../../test/citationPartialFailureStatus";
import { createGuidedLessonFixture } from "../../test/guidedLesson";

type FetchTocFunction = typeof import("../services/guided").fetchTOC;
type GuidedLesson = Awaited<ReturnType<FetchTocFunction>>[number];
type GuidedCitationFetchResult = Awaited<
  ReturnType<typeof import("../services/guided").fetchGuidedLessonCitations>
>;
type GuidedCitationFetchOptions = Parameters<
  typeof import("../services/guided").fetchGuidedLessonCitations
>[1];
type GuidedStreamCallbacks = import("../services/guided").GuidedStreamCallbacks;
type ClearChatFetch = (
  ...args: Parameters<typeof fetch>
) => Promise<Pick<Response, "ok" | "status" | "statusText" | "text">>;

const fetchTocMock = vi.fn<FetchTocFunction>();
const streamLessonContentMock = vi.fn<typeof import("../services/guided").streamLessonContent>();
const fetchGuidedLessonCitationsMock =
  vi.fn<typeof import("../services/guided").fetchGuidedLessonCitations>();
const streamGuidedChatMock = vi.fn<typeof import("../services/guided").streamGuidedChat>();
const TERMINAL_GUIDED_STREAM_FAILURE_MESSAGE = "The guided provider ended the stream";
const TEST_GUIDED_LESSON = createGuidedLessonFixture("intro", "Test Lesson", "Lesson summary");
const OFFSCREEN_MESSAGES_SCROLL_HEIGHT = 1_000;
const STREAMED_MESSAGES_SCROLL_HEIGHT = 3_657;
const VISIBLE_MESSAGES_CONTAINER_HEIGHT = 200;
const SCROLLED_AWAY_SCROLL_TOP = 600;
const NEW_UPDATES_INDICATOR_NAME = "1 new updates, jump to bottom";
const ANY_NEW_UPDATES_INDICATOR_NAME = /jump to/i;

vi.mock("../services/guided", async () => {
  const actualGuidedService =
    await vi.importActual<typeof import("../services/guided")>("../services/guided");
  return {
    ...actualGuidedService,
    fetchTOC: fetchTocMock,
    streamLessonContent: streamLessonContentMock,
    fetchGuidedLessonCitations: fetchGuidedLessonCitationsMock,
    streamGuidedChat: streamGuidedChatMock,
  };
});

async function renderLearnView() {
  const LearnViewComponent = (await import("./LearnView.svelte")).default;
  return render(LearnViewComponent);
}

async function openLessonAndSendMessage(
  learnView: Awaited<ReturnType<typeof renderLearnView>>,
  lessonName: RegExp,
  guidedQuestion: string,
): Promise<void> {
  await fireEvent.click(await learnView.findByRole("button", { name: lessonName }));
  await fireEvent.input(learnView.getByLabelText("Message input"), {
    target: { value: guidedQuestion },
  });
  await fireEvent.click(learnView.getByRole("button", { name: "Send message" }));
}

async function openMobileGuidedChat(learnView: Awaited<ReturnType<typeof renderLearnView>>) {
  await fireEvent.click(await learnView.findByRole("button", { name: /test lesson/i }));
  const mobileChatTrigger = learnView.getByRole("button", {
    name: "Ask questions about this lesson",
  });
  await fireEvent.click(mobileChatTrigger);

  const mobileChatDrawer = await learnView.findByRole("dialog", {
    name: "Lesson chat",
  });
  const mobileMessageInput = mobileChatDrawer.querySelector("textarea[aria-label='Message input']");
  if (!(mobileMessageInput instanceof HTMLTextAreaElement)) {
    throw new Error("Expected mobile message input element to be a textarea");
  }
  const mobileSendButton = mobileChatDrawer.querySelector("button[aria-label='Send message']");
  if (!(mobileSendButton instanceof HTMLButtonElement)) {
    throw new Error("Expected mobile send button element to be a button");
  }

  return { mobileChatTrigger, mobileMessageInput, mobileSendButton };
}

async function submitMobileGuidedMessage(
  mobileMessageInput: HTMLTextAreaElement,
  mobileSendButton: HTMLButtonElement,
): Promise<void> {
  await fireEvent.input(mobileMessageInput, {
    target: { value: "Explain records" },
  });
  await fireEvent.click(mobileSendButton);
  await vi.waitFor(() => expect(mobileMessageInput).toHaveAttribute("readonly"));
}

function configureLessonCatalog(...guidedLessons: GuidedLesson[]): void {
  fetchTocMock.mockResolvedValue(guidedLessons);
}

function configureLoadedLesson(guidedLesson: GuidedLesson): void {
  configureLessonCatalog(guidedLesson);
  streamLessonContentMock.mockImplementation(async (_lessonSlug, lessonStreamCallbacks) => {
    lessonStreamCallbacks.onChunk("# Lesson");
  });
  fetchGuidedLessonCitationsMock.mockResolvedValue({ success: true, citations: [] });
}

function configureGuidedChatWithPendingStream() {
  streamLessonContentMock.mockImplementation(async (_lessonSlug, lessonStreamCallbacks) => {
    lessonStreamCallbacks.onChunk("# Lesson");
  });
  fetchGuidedLessonCitationsMock.mockResolvedValue({ success: true, citations: [] });
  streamGuidedChatMock.mockImplementation(async () => new Promise<void>(() => {}));
}

function makeDesktopMessagesContainerAppearScrolledAway(messagesContainer: HTMLElement) {
  Object.defineProperties(messagesContainer, {
    scrollTop: { configurable: true, value: 0, writable: true },
    scrollHeight: {
      configurable: true,
      value: OFFSCREEN_MESSAGES_SCROLL_HEIGHT,
    },
    clientHeight: {
      configurable: true,
      value: VISIBLE_MESSAGES_CONTAINER_HEIGHT,
    },
  });
}

async function openLessonWithPendingNewUpdatesIndicator(initialLessonName: RegExp) {
  configureGuidedChatWithPendingStream();

  let guidedStreamCallbacks: GuidedStreamCallbacks | undefined;
  streamGuidedChatMock.mockImplementation(
    async (
      _sessionId: string,
      _lessonSlug: string,
      _guidedQuestion: string,
      activeStreamCallbacks: GuidedStreamCallbacks,
    ) => {
      guidedStreamCallbacks = activeStreamCallbacks;
      return new Promise<void>(() => {});
    },
  );

  const learnView = await renderLearnView();
  const initialLessonButton = await learnView.findByRole("button", {
    name: initialLessonName,
  });
  await fireEvent.click(initialLessonButton);
  await tick();

  const messagesContainer = learnView.container.querySelector<HTMLElement>(
    ".chat-panel--desktop .messages-container",
  );
  if (!messagesContainer) {
    throw new Error("Expected the desktop messages container to be rendered");
  }
  makeDesktopMessagesContainerAppearScrolledAway(messagesContainer);

  vi.useFakeTimers();
  const messageInput = learnView.getByLabelText("Message input");
  if (!(messageInput instanceof HTMLTextAreaElement)) {
    throw new Error("Expected message input element to be a textarea");
  }
  await fireEvent.input(messageInput, { target: { value: "Hi" } });
  await fireEvent.click(learnView.getByRole("button", { name: "Send message" }));
  await tick();
  await vi.waitFor(() => expect(guidedStreamCallbacks).toBeDefined());

  // Only a genuine scroll-away disengages follow; content growth alone never
  // surfaces the indicator.
  await fireEvent.wheel(messagesContainer);
  await fireEvent.scroll(messagesContainer);

  const activeGuidedStreamCallbacks = guidedStreamCallbacks;
  if (!activeGuidedStreamCallbacks) {
    throw new Error("Expected guided stream callbacks to be captured");
  }
  activeGuidedStreamCallbacks.onChunk("Off-screen chunk");
  await tick();

  return learnView;
}

describe("LearnView guided chat streaming stability", () => {
  beforeEach(() => {
    fetchTocMock.mockReset();
    streamLessonContentMock.mockReset();
    fetchGuidedLessonCitationsMock.mockReset();
    streamGuidedChatMock.mockReset();
    configureLoadedLesson(TEST_GUIDED_LESSON);
  });

  afterEach(() => {
    vi.useRealTimers();
    vi.unstubAllGlobals();
  });

  it("keeps the All Lessons back control named when its visual label is hidden on mobile", async () => {
    const { findByRole } = await renderLearnView();
    const lessonButton = await findByRole("button", { name: /test lesson/i });
    await fireEvent.click(lessonButton);

    const allLessonsButton = await findByRole("button", { name: "All Lessons" });
    expect(allLessonsButton).toHaveAttribute("aria-label", "All Lessons");
    expect(allLessonsButton).toHaveTextContent("All Lessons");

    await fireEvent.click(allLessonsButton);
    expect(await findByRole("button", { name: /test lesson/i })).toBeInTheDocument();
  });

  it("returns focus to the mobile chat trigger after closing the drawer", async () => {
    const learnView = await renderLearnView();
    await fireEvent.click(await learnView.findByRole("button", { name: /test lesson/i }));

    const mobileChatTrigger = learnView.getByRole("button", {
      name: "Ask questions about this lesson",
    });
    mobileChatTrigger.focus();
    await fireEvent.click(mobileChatTrigger);

    const mobileChatDialog = await learnView.findByRole("dialog", {
      name: "Lesson chat",
    });
    expect(mobileChatDialog).toBeInstanceOf(HTMLDialogElement);
    expect(mobileChatDialog).toHaveAttribute("aria-modal", "true");
    expect(mobileChatDialog).toHaveAttribute("open");

    const closeChatButton = await learnView.findByRole("button", { name: "Close chat" });
    closeChatButton.focus();
    await fireEvent.click(closeChatButton);
    await tick();

    expect(mobileChatTrigger).toHaveFocus();
  });

  it("closes the modal mobile chat drawer with Escape and returns focus to its trigger", async () => {
    const learnView = await renderLearnView();
    await fireEvent.click(await learnView.findByRole("button", { name: /test lesson/i }));

    const mobileChatTrigger = learnView.getByRole("button", {
      name: "Ask questions about this lesson",
    });
    mobileChatTrigger.focus();
    await fireEvent.click(mobileChatTrigger);

    const mobileChatDialog = await learnView.findByRole("dialog", {
      name: "Lesson chat",
    });
    await fireEvent(mobileChatDialog, new Event("cancel", { cancelable: true }));
    await tick();

    expect(mobileChatDialog).not.toHaveAttribute("open");
    expect(mobileChatTrigger).toHaveFocus();

    await fireEvent.click(mobileChatTrigger);
    await tick();

    expect(mobileChatDialog).toHaveAttribute("open");
  });

  it("closes the modal mobile chat drawer when its parent state closes", async () => {
    const learnView = await renderLearnView();
    await fireEvent.click(await learnView.findByRole("button", { name: /test lesson/i }));

    const mobileChatTrigger = learnView.getByRole("button", {
      name: "Ask questions about this lesson",
    });
    await fireEvent.click(mobileChatTrigger);

    const mobileChatDialog = await learnView.findByRole("dialog", {
      name: "Lesson chat",
    });
    await fireEvent.click(mobileChatTrigger);
    await tick();

    expect(mobileChatDialog).not.toHaveAttribute("open");
    expect(mobileChatTrigger).toHaveFocus();

    await fireEvent.click(mobileChatTrigger);
    await tick();

    expect(mobileChatDialog).toHaveAttribute("open");
  });

  it("preserves mobile drawer input focus when it remains in the form during streaming", async () => {
    let completeStream: () => void = () => {
      throw new Error("Expected guided stream completion callback to be set");
    };
    streamGuidedChatMock.mockImplementation(
      () =>
        new Promise<void>((resolve) => {
          completeStream = resolve;
        }),
    );

    const learnView = await renderLearnView();
    const { mobileMessageInput, mobileSendButton } = await openMobileGuidedChat(learnView);
    mobileMessageInput.focus();

    await submitMobileGuidedMessage(mobileMessageInput, mobileSendButton);
    expect(mobileMessageInput).toHaveFocus();

    completeStream();

    await vi.waitFor(() => {
      expect(mobileMessageInput).not.toHaveAttribute("readonly");
      expect(mobileMessageInput).toHaveFocus();
    });
  });

  it("does not restore mobile drawer input focus after a send button stream completes", async () => {
    let completeStream: () => void = () => {
      throw new Error("Expected guided stream completion callback to be set");
    };
    streamGuidedChatMock.mockImplementation(
      () =>
        new Promise<void>((resolve) => {
          completeStream = resolve;
        }),
    );

    const learnView = await renderLearnView();
    const { mobileMessageInput, mobileSendButton } = await openMobileGuidedChat(learnView);
    await submitMobileGuidedMessage(mobileMessageInput, mobileSendButton);

    const transientFocusControl = document.createElement("button");
    learnView.container.append(transientFocusControl);
    transientFocusControl.focus();
    transientFocusControl.remove();
    expect(document.activeElement).toBe(document.body);

    completeStream();

    await vi.waitFor(() => {
      expect(mobileMessageInput).not.toHaveAttribute("readonly");
      expect(document.activeElement).toBe(document.body);
    });
  });

  it("preserves mobile trigger focus after a submitted stream completes", async () => {
    let completeStream: () => void = () => {
      throw new Error("Expected guided stream completion callback to be set");
    };
    streamGuidedChatMock.mockImplementation(
      () =>
        new Promise<void>((resolve) => {
          completeStream = resolve;
        }),
    );

    const learnView = await renderLearnView();
    const { mobileChatTrigger, mobileMessageInput, mobileSendButton } =
      await openMobileGuidedChat(learnView);
    await submitMobileGuidedMessage(mobileMessageInput, mobileSendButton);

    mobileChatTrigger.focus();
    expect(mobileChatTrigger).toHaveFocus();

    completeStream();

    await vi.waitFor(() => expect(mobileMessageInput).not.toHaveAttribute("readonly"));
    expect(mobileChatTrigger).toHaveFocus();
  });

  it("keeps the guided assistant message DOM node stable when the stream completes", async () => {
    let completeStream: () => void = () => {
      throw new Error("Expected guided stream completion callback to be set");
    };
    streamGuidedChatMock.mockImplementation(async (_sessionId, _slug, _message, callbacks) => {
      callbacks.onStatus?.({ message: "Searching", details: "Loading sources" });

      await Promise.resolve();
      callbacks.onChunk("Hello");

      await Promise.resolve();
      callbacks.onCitations?.([{ url: "https://example.com", title: "Example" }]);

      return new Promise<void>((resolve) => {
        completeStream = resolve;
      });
    });

    const learnView = await renderLearnView();
    await openLessonAndSendMessage(learnView, /test lesson/i, "Hi");

    const assistantTextElement = await learnView.findByText("Hello");
    await tick();

    const assistantMessageElement = assistantTextElement.closest(
      ".chat-panel--desktop .message.assistant",
    );
    expect(assistantMessageElement).not.toBeNull();

    expect(
      learnView.container.querySelector(".chat-panel--desktop .message.assistant .cursor.visible"),
    ).not.toBeNull();

    completeStream();
    await tick();

    const assistantTextElementAfter = await learnView.findByText("Hello");
    const assistantMessageElementAfter = assistantTextElementAfter.closest(
      ".chat-panel--desktop .message.assistant",
    );

    expect(assistantMessageElementAfter).toBe(assistantMessageElement);
    expect(
      learnView.container.querySelector(".chat-panel--desktop .message.assistant .cursor.visible"),
    ).toBeNull();
  });

  it("keeps a nonzero guided citation failure visible after stream completion", async () => {
    const citationWarning = createCitationPartialFailureStatusFixture();
    let completeStream: () => void = () => {
      throw new Error("Expected guided stream completion callback to be set");
    };
    streamGuidedChatMock.mockImplementation(
      async (_sessionId, _lessonSlug, _message, streamCallbacks) => {
        streamCallbacks.onStatus?.(citationWarning);
        streamCallbacks.onChunk("Records are immutable data carriers.");
        return new Promise<void>((resolve) => {
          completeStream = resolve;
        });
      },
    );

    const learnView = await renderLearnView();
    await openLessonAndSendMessage(learnView, /test lesson/i, "Explain records");

    const warningRegion = await learnView.findByRole("status", {
      name: "Citation warning",
    });
    expect(warningRegion).toHaveTextContent(citationWarning.message);

    completeStream();
    await vi.waitFor(() =>
      expect(
        learnView.container.querySelector(
          ".chat-panel--desktop .message.assistant .cursor.visible",
        ),
      ).toBeNull(),
    );

    expect(learnView.getByRole("status", { name: "Citation warning" })).toBe(warningRegion);
  });

  it("removes a guided citation warning when the response stream fails", async () => {
    const citationWarning = createCitationPartialFailureStatusFixture();
    const guidedStreamFailure = Promise.withResolvers<void>();
    streamGuidedChatMock.mockImplementation(
      async (_sessionId, _lessonSlug, _message, streamCallbacks) => {
        streamCallbacks.onStatus?.(citationWarning);
        streamCallbacks.onChunk("Incomplete guided response");
        return guidedStreamFailure.promise;
      },
    );

    const learnView = await renderLearnView();
    await openLessonAndSendMessage(learnView, /test lesson/i, "Explain records");
    expect(await learnView.findByRole("status", { name: "Citation warning" })).toHaveTextContent(
      citationWarning.message,
    );

    guidedStreamFailure.reject(new Error(TERMINAL_GUIDED_STREAM_FAILURE_MESSAGE));

    expect(await learnView.findByText("Incomplete guided response")).toBeInTheDocument();
    expect(await learnView.findByRole("alert")).toHaveTextContent(
      TERMINAL_GUIDED_STREAM_FAILURE_MESSAGE,
    );
    expect(learnView.queryByRole("status", { name: "Citation warning" })).toBeNull();
  });

  it("renders a visible guided error bubble when the stream fails before text", async () => {
    streamGuidedChatMock.mockRejectedValue(new Error(TERMINAL_GUIDED_STREAM_FAILURE_MESSAGE));

    const learnView = await renderLearnView();
    await openLessonAndSendMessage(learnView, /test lesson/i, "Explain records");

    const errorMessage = await learnView.findByText(TERMINAL_GUIDED_STREAM_FAILURE_MESSAGE);
    expect(errorMessage.closest(".message.assistant.error")).not.toBeNull();
  });

  it("reveals a terminal guided error above the composer after prior content scrolls the list", async () => {
    streamGuidedChatMock.mockRejectedValue(new Error(TERMINAL_GUIDED_STREAM_FAILURE_MESSAGE));

    const learnView = await renderLearnView();
    await fireEvent.click(await learnView.findByRole("button", { name: /test lesson/i }));

    const messagesContainer = learnView.container.querySelector<HTMLElement>(
      ".chat-panel--desktop .messages-container",
    );
    if (!messagesContainer) {
      throw new Error("Expected the desktop messages container to be rendered");
    }
    // scrollHeight grows once the terminal error bubble renders, modeling the
    // real DOM growth the final reveal must scroll to. At send time only the
    // user message is present, so the send-time scrollOnce targets the shorter
    // height; the final reveal after the error must target the taller one.
    Object.defineProperties(messagesContainer, {
      scrollTop: { configurable: true, value: 0, writable: true },
      scrollHeight: {
        configurable: true,
        get() {
          return messagesContainer.querySelector(".message.assistant.error")
            ? OFFSCREEN_MESSAGES_SCROLL_HEIGHT + 400
            : OFFSCREEN_MESSAGES_SCROLL_HEIGHT;
        },
      },
      clientHeight: {
        configurable: true,
        value: VISIBLE_MESSAGES_CONTAINER_HEIGHT,
      },
    });
    const scrollToSpy = vi.spyOn(messagesContainer, "scrollTo");

    await fireEvent.input(learnView.getByLabelText("Message input"), {
      target: { value: "Explain records" },
    });
    await fireEvent.click(learnView.getByRole("button", { name: "Send message" }));

    const errorMessage = await learnView.findByText(TERMINAL_GUIDED_STREAM_FAILURE_MESSAGE);
    expect(errorMessage.closest(".message.assistant.error")).not.toBeNull();

    const grownScrollHeight = OFFSCREEN_MESSAGES_SCROLL_HEIGHT + 400;
    await vi.waitFor(() => {
      const finalRevealCall = scrollToSpy.mock.calls
        .map((scrollArguments) => scrollArguments[0])
        .find(
          (scrollOptions) =>
            typeof scrollOptions === "object" &&
            scrollOptions !== null &&
            "top" in scrollOptions &&
            (scrollOptions as { top: number }).top === grownScrollHeight,
        );
      expect(finalRevealCall).toBeDefined();
    });
  });

  it("retries a retryable guided failure with the original question", async () => {
    const { StreamFailureError } = await import("../services/sse");
    const retryableStreamFailure = new StreamFailureError({
      message: "Response preparation timed out",
      details: "Java documentation retrieval did not complete in time. Please retry.",
      code: "retrieval.timeout",
      retryable: true,
      stage: "retrieval",
    });
    streamGuidedChatMock
      .mockRejectedValueOnce(retryableStreamFailure)
      .mockImplementation(async (_sessionId, _lessonSlug, _message, streamCallbacks) => {
        streamCallbacks.onChunk("Recovered guided answer");
      });

    const learnView = await renderLearnView();
    await openLessonAndSendMessage(learnView, /test lesson/i, "Explain records");

    const retryButton = await learnView.findByRole("button", { name: "Retry" });
    await fireEvent.click(retryButton);

    expect(await learnView.findByText("Recovered guided answer")).toBeInTheDocument();
    expect(streamGuidedChatMock).toHaveBeenCalledTimes(2);
    expect(streamGuidedChatMock.mock.calls[1]?.[2]).toBe("Explain records");
    expect(learnView.queryByText("Response preparation timed out")).toBeNull();
    expect(learnView.container.querySelectorAll(".message.user")).toHaveLength(1);
  });

  it("offers no retry control for a non-retryable guided failure", async () => {
    streamGuidedChatMock.mockRejectedValue(new Error(TERMINAL_GUIDED_STREAM_FAILURE_MESSAGE));

    const learnView = await renderLearnView();
    await openLessonAndSendMessage(learnView, /test lesson/i, "Explain records");

    await learnView.findByText(TERMINAL_GUIDED_STREAM_FAILURE_MESSAGE);
    expect(learnView.queryByRole("button", { name: "Retry" })).toBeNull();
  });

  it("opens the lesson named by the slug route prop", async () => {
    const LearnViewComponent = (await import("./LearnView.svelte")).default;
    const learnView = render(LearnViewComponent, { props: { selectedSlug: "intro" } });

    expect(await learnView.findByRole("button", { name: "All Lessons" })).toBeInTheDocument();
    const expectedAbortSignal: unknown = expect.any(AbortSignal);
    expect(streamLessonContentMock).toHaveBeenCalledWith(
      "intro",
      expect.objectContaining({ signal: expectedAbortSignal }),
    );
  });

  it("falls back to the lesson list for an unknown slug route", async () => {
    const LearnViewComponent = (await import("./LearnView.svelte")).default;
    const learnView = render(LearnViewComponent, { props: { selectedSlug: "missing-lesson" } });

    expect(await learnView.findByRole("button", { name: /test lesson/i })).toBeInTheDocument();
    expect(streamLessonContentMock).not.toHaveBeenCalled();
  });

  it("treats invisible guided chunks as an empty failed response", async () => {
    streamGuidedChatMock.mockImplementation(
      async (_sessionId, _lessonSlug, _message, callbacks) => {
        callbacks.onChunk(" \t\n\u061C\u202E\u2066\u{E0001}");
        throw new Error(TERMINAL_GUIDED_STREAM_FAILURE_MESSAGE);
      },
    );

    const learnView = await renderLearnView();
    await openLessonAndSendMessage(learnView, /test lesson/i, "Explain records");

    const errorMessage = await learnView.findByText(TERMINAL_GUIDED_STREAM_FAILURE_MESSAGE);
    expect(errorMessage.closest(".message.assistant.error")).not.toBeNull();
    expect(learnView.container.querySelector(".stream-error")).toBeNull();
  });

  it("keeps guided connecting indicators active for an unresolved invisible chunk", async () => {
    streamGuidedChatMock.mockImplementation(
      async (_sessionId, _lessonSlug, _message, callbacks) => {
        callbacks.onChunk("\u061C\u202E\u2066\u{E0001}");
        return new Promise<void>(() => {});
      },
    );

    const learnView = await renderLearnView();
    await openLessonAndSendMessage(learnView, /test lesson/i, "Explain records");

    await vi.waitFor(() =>
      expect(
        learnView.container.querySelector(
          '.chat-panel--desktop .thinking-indicator[role="status"]',
        ),
      ).not.toBeNull(),
    );
    expect(
      learnView.container.querySelector(".chat-panel--desktop .thinking-indicator .status-message")
        ?.textContent,
    ).toBe("Connecting");
  });

  it("shows the provider selected for the active guided stream", async () => {
    streamGuidedChatMock.mockImplementation(
      async (_sessionId, _lessonSlug, _message, callbacks) => {
        callbacks.onProvider?.({ provider: "OpenAI" });
        return new Promise<void>(() => {});
      },
    );

    const learnView = await renderLearnView();
    await openLessonAndSendMessage(learnView, /test lesson/i, "Explain records");

    expect(await learnView.findAllByText("Provider: OpenAI")).not.toHaveLength(0);
  });

  it("clears the new-updates indicator when clearing chat", async () => {
    vi.stubGlobal(
      "fetch",
      vi.fn<ClearChatFetch>().mockResolvedValue({
        ok: true,
        status: 200,
        statusText: "OK",
        text: async () => "",
      }),
    );

    const learnView = await openLessonWithPendingNewUpdatesIndicator(/test lesson/i);

    await vi.runAllTimersAsync();
    await tick();

    expect(learnView.getByRole("button", { name: NEW_UPDATES_INDICATOR_NAME })).toBeInTheDocument();

    await fireEvent.click(learnView.getByRole("button", { name: "Clear chat" }));
    await tick();

    expect(learnView.queryByRole("button", { name: ANY_NEW_UPDATES_INDICATOR_NAME })).toBeNull();
  });

  it("shows one new update when an active stream grows off-screen", async () => {
    let activeGuidedStreamCallbacks: GuidedStreamCallbacks | undefined;
    streamGuidedChatMock.mockImplementation(
      async (
        _sessionId: string,
        _lessonSlug: string,
        _guidedQuestion: string,
        guidedStreamCallbacks: GuidedStreamCallbacks,
      ) => {
        activeGuidedStreamCallbacks = guidedStreamCallbacks;
        return new Promise<void>(() => {});
      },
    );

    const learnView = await renderLearnView();
    await fireEvent.click(await learnView.findByRole("button", { name: /test lesson/i }));

    const messagesContainer = learnView.container.querySelector<HTMLElement>(
      ".chat-panel--desktop .messages-container",
    );
    if (!messagesContainer) {
      throw new Error("Expected the desktop messages container to be rendered");
    }
    Object.defineProperties(messagesContainer, {
      scrollTop: { configurable: true, value: 800 },
      scrollHeight: { configurable: true, value: OFFSCREEN_MESSAGES_SCROLL_HEIGHT },
      clientHeight: {
        configurable: true,
        value: VISIBLE_MESSAGES_CONTAINER_HEIGHT,
      },
    });

    await fireEvent.input(learnView.getByLabelText("Message input"), {
      target: { value: "Explain the lesson" },
    });
    await fireEvent.click(learnView.getByRole("button", { name: "Send message" }));
    await vi.waitFor(() => expect(activeGuidedStreamCallbacks).toBeDefined());

    const guidedStreamCallbacks = activeGuidedStreamCallbacks;
    if (!guidedStreamCallbacks) {
      throw new Error("Expected guided stream callbacks to be captured");
    }
    expect(learnView.queryByRole("button", { name: ANY_NEW_UPDATES_INDICATOR_NAME })).toBeNull();

    // Disengage follow with a genuine scroll-away before the stream grows.
    await fireEvent.wheel(messagesContainer);
    Object.defineProperties(messagesContainer, {
      scrollTop: { configurable: true, value: SCROLLED_AWAY_SCROLL_TOP },
    });
    await fireEvent.scroll(messagesContainer);

    vi.useFakeTimers();
    guidedStreamCallbacks.onChunk("First off-screen chunk");
    Object.defineProperties(messagesContainer, {
      scrollHeight: {
        configurable: true,
        value: STREAMED_MESSAGES_SCROLL_HEIGHT,
      },
    });
    await tick();
    await vi.advanceTimersByTimeAsync(100);

    guidedStreamCallbacks.onChunk("Second off-screen chunk");
    await tick();
    await vi.advanceTimersByTimeAsync(50);
    await tick();

    expect(learnView.getByRole("button", { name: NEW_UPDATES_INDICATOR_NAME })).toBeInTheDocument();
  });

  it("clears the new-updates indicator when switching lessons", async () => {
    configureLessonCatalog(
      createGuidedLessonFixture("intro", "Intro Lesson", "Lesson summary"),
      createGuidedLessonFixture("classes", "Classes Lesson", "Classes summary"),
    );

    const learnView = await openLessonWithPendingNewUpdatesIndicator(/intro lesson/i);

    await fireEvent.click(learnView.getByRole("button", { name: "All Lessons" }));
    await fireEvent.click(learnView.getByRole("button", { name: /classes lesson/i }));
    await vi.runAllTimersAsync();
    await tick();

    expect(learnView.queryByRole("button", { name: ANY_NEW_UPDATES_INDICATOR_NAME })).toBeNull();
  });

  it("cancels the guided stream and clears messages without late writes after clear chat", async () => {
    const fetchMock = vi.fn<ClearChatFetch>().mockResolvedValue({
      ok: true,
      status: 200,
      statusText: "OK",
      text: async () => "",
    });
    vi.stubGlobal("fetch", fetchMock);

    const guidedSessionIds: string[] = [];
    const abortSignalsByStream: Array<AbortSignal | undefined> = [];
    let hasIssuedClear = false;

    streamGuidedChatMock.mockImplementation(async (sessionId, _slug, _message, callbacks) => {
      guidedSessionIds.push(sessionId);
      abortSignalsByStream.push(callbacks.signal);
      callbacks.onChunk(hasIssuedClear ? "Hello again" : "Hello");

      if (hasIssuedClear) {
        return;
      }

      const streamAbortSignal = callbacks.signal;
      if (!streamAbortSignal) {
        throw new Error("Expected LearnView to pass an AbortSignal for guided streaming");
      }

      return new Promise<void>((resolve) => {
        streamAbortSignal.addEventListener(
          "abort",
          () => {
            // Simulate a late chunk arriving after Clear Chat.
            void Promise.resolve().then(() => callbacks.onChunk("Late chunk"));
            resolve();
          },
          { once: true },
        );
      });
    });

    const { findByRole, getByLabelText, getByRole, findByText, queryByText } =
      await renderLearnView();

    const lessonButton = await findByRole("button", { name: /test lesson/i });
    await fireEvent.click(lessonButton);

    const inputElement = getByLabelText("Message input");
    if (!(inputElement instanceof HTMLTextAreaElement)) {
      throw new Error("Expected message input element to be a textarea");
    }
    await fireEvent.input(inputElement, { target: { value: "Hi" } });

    const sendButton = getByRole("button", { name: "Send message" });
    await fireEvent.click(sendButton);

    await findByText("Hello");

    const clearChatButton = getByRole("button", { name: "Clear chat" });
    await fireEvent.click(clearChatButton);
    hasIssuedClear = true;
    await tick();

    expect(queryByText("Hello")).toBeNull();
    expect(queryByText("Late chunk")).toBeNull();

    const inputElementAfterClear = getByLabelText("Message input");
    if (!(inputElementAfterClear instanceof HTMLTextAreaElement)) {
      throw new Error("Expected message input element to be a textarea");
    }
    await fireEvent.input(inputElementAfterClear, { target: { value: "Hi again" } });

    const sendButtonAfterClear = getByRole("button", { name: "Send message" });
    await fireEvent.click(sendButtonAfterClear);

    await findByText("Hello again");

    expect(guidedSessionIds).toHaveLength(2);
    const [clearedSessionId, nextSessionId] = guidedSessionIds;
    assert.isDefined(
      clearedSessionId,
      "Expected the guided stream to record the cleared session ID",
    );
    expect(nextSessionId).not.toBe(clearedSessionId);

    expect(fetchMock).toHaveBeenCalledWith(
      `/api/chat/clear?sessionId=${encodeURIComponent(clearedSessionId)}`,
      expect.objectContaining({ method: "POST" }),
    );
    expect(abortSignalsByStream[0]?.aborted ?? false).toBe(true);
  });

  it("ignores stale citations when the same lesson is reselected", async () => {
    streamLessonContentMock.mockImplementation(async (_lessonSlug, lessonStreamCallbacks) => {
      lessonStreamCallbacks.onChunk("# Lesson");
    });
    const firstCitationRequest = Promise.withResolvers<GuidedCitationFetchResult>();
    const currentCitationRequest = Promise.withResolvers<GuidedCitationFetchResult>();
    let firstCitationAbortSignal: AbortSignal | undefined;
    fetchGuidedLessonCitationsMock
      .mockImplementationOnce(
        (_lessonSlug: string, citationFetchOptions: GuidedCitationFetchOptions = {}) => {
          firstCitationAbortSignal = citationFetchOptions.signal;
          return firstCitationRequest.promise;
        },
      )
      .mockReturnValueOnce(currentCitationRequest.promise);

    const learnView = await renderLearnView();
    await fireEvent.click(await learnView.findByRole("button", { name: /test lesson/i }));
    await vi.waitFor(() => expect(fetchGuidedLessonCitationsMock).toHaveBeenCalledTimes(1));

    await fireEvent.click(learnView.getByRole("button", { name: "All Lessons" }));
    expect(firstCitationAbortSignal?.aborted).toBe(true);
    await fireEvent.click(await learnView.findByRole("button", { name: /test lesson/i }));
    await vi.waitFor(() => expect(fetchGuidedLessonCitationsMock).toHaveBeenCalledTimes(2));

    currentCitationRequest.resolve({
      success: true,
      citations: [{ url: "https://example.com/current", title: "Current Source" }],
    });
    await fireEvent.click(await learnView.findByRole("button", { name: /1 source/i }));
    expect(await learnView.findByText("Current Source")).toBeInTheDocument();

    firstCitationRequest.resolve({
      success: true,
      citations: [{ url: "https://example.com/stale", title: "Stale Source" }],
    });
    await tick();

    expect(learnView.queryByText("Stale Source")).toBeNull();
    expect(learnView.getByText("Current Source")).toBeInTheDocument();
  });

  it("aborts lesson and guided streams when the view unmounts", async () => {
    let lessonStreamSignal: AbortSignal | undefined;
    streamLessonContentMock.mockImplementation(async (_lessonSlug, lessonStreamCallbacks) => {
      lessonStreamSignal = lessonStreamCallbacks.signal;
      return new Promise<void>((resolve) => {
        lessonStreamSignal?.addEventListener("abort", () => resolve(), { once: true });
      });
    });
    let guidedStreamSignal: AbortSignal | undefined;
    streamGuidedChatMock.mockImplementation(
      async (_sessionId, _lessonSlug, _message, callbacks) => {
        guidedStreamSignal = callbacks.signal;
        return new Promise<void>((resolve) => {
          guidedStreamSignal?.addEventListener("abort", () => resolve(), { once: true });
        });
      },
    );

    const learnView = await renderLearnView();
    await fireEvent.click(await learnView.findByRole("button", { name: /test lesson/i }));
    await vi.waitFor(() => expect(lessonStreamSignal).toBeDefined());
    await fireEvent.input(learnView.getByLabelText("Message input"), {
      target: { value: "Explain records" },
    });
    await fireEvent.click(learnView.getByRole("button", { name: "Send message" }));
    await vi.waitFor(() => expect(guidedStreamSignal).toBeDefined());

    learnView.unmount();

    expect(lessonStreamSignal?.aborted).toBe(true);
    expect(guidedStreamSignal?.aborted).toBe(true);
  });
});
