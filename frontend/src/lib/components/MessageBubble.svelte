<script lang="ts">
  import AssistantMarkdownBody from "./AssistantMarkdownBody.svelte";
  import type { ChatMessage } from "../services/chat";
  import { isRecoverableCsrfErrorMessage } from "../services/csrf";

  interface Props {
    message: ChatMessage;
    index: number;
    isStreaming?: boolean;
    /** Re-runs the question behind a failed, retryable assistant message. */
    onRetry?: ((message: ChatMessage) => void) | undefined;
  }

  let { message, index, isStreaming = false, onRetry }: Props = $props();

  /** Visual feedback state for clipboard operations. */
  let copyState = $state<"idle" | "success" | "error">("idle");

  let showCsrfRefreshButton = $derived(
    message.role === "assistant" &&
      message.isError === true &&
      isRecoverableCsrfErrorMessage(message.messageText),
  );

  let showRetryButton = $derived(
    message.role === "assistant" &&
      message.errorRetryable === true &&
      !showCsrfRefreshButton &&
      onRetry !== undefined,
  );

  /** Duration to show copy feedback before returning to idle. */
  const COPY_FEEDBACK_DURATION_MS = 1500;

  /**
   * Copies text to clipboard with visual feedback.
   * Shows success/error state briefly before returning to idle.
   */
  async function copyToClipboard(text: string): Promise<void> {
    try {
      await navigator.clipboard.writeText(text);
      copyState = "success";
    } catch {
      copyState = "error";
    }

    setTimeout(() => {
      copyState = "idle";
    }, COPY_FEEDBACK_DURATION_MS);
  }

  let animationDelay = $derived(`${Math.min(index * 50, 200)}ms`);

  function reloadCurrentPage(): void {
    if (typeof window === "undefined") {
      return;
    }
    window.location.reload();
  }
</script>

<div
  class="message"
  class:user={message.role === "user"}
  class:assistant={message.role === "assistant"}
  class:error={message.isError}
  class:streaming={isStreaming}
  style:animation-delay={animationDelay}
>
  {#if message.role === "assistant"}
    <div class="avatar">
      <svg
        viewBox="0 0 24 24"
        fill="none"
        stroke="currentColor"
        stroke-width="1.5"
        aria-hidden="true"
      >
        <path
          d="M9.813 15.904 9 18.75l-.813-2.846a4.5 4.5 0 0 0-3.09-3.09L2.25 12l2.846-.813a4.5 4.5 0 0 0 3.09-3.09L9 5.25l.813 2.846a4.5 4.5 0 0 0 3.09 3.09L15.75 12l-2.846.813a4.5 4.5 0 0 0-3.09 3.09ZM18.259 8.715 18 9.75l-.259-1.035a3.375 3.375 0 0 0-2.455-2.456L14.25 6l1.036-.259a3.375 3.375 0 0 0 2.455-2.456L18 2.25l.259 1.035a3.375 3.375 0 0 0 2.456 2.456L21.75 6l-1.035.259a3.375 3.375 0 0 0-2.456 2.456ZM16.894 20.567 16.5 21.75l-.394-1.183a2.25 2.25 0 0 0-1.423-1.423L13.5 18.75l1.183-.394a2.25 2.25 0 0 0 1.423-1.423l.394-1.183.394 1.183a2.25 2.25 0 0 0 1.423 1.423l1.183.394-1.183.394a2.25 2.25 0 0 0-1.423 1.423Z"
        />
      </svg>
    </div>
  {/if}

  {#if message.role === "user"}
    <!-- svelte-ignore a11y_no_noninteractive_tabindex (WCAG 2.1.1 requires the scrollable message region to be keyboard focusable.) -->
    <div class="bubble" role="region" aria-label={`Your message ${index + 1}`} tabindex="0">
      <p class="user-text">{message.messageText}</p>
    </div>
  {:else}
    <div class="bubble">
      <AssistantMarkdownBody markdown={message.messageText} {isStreaming} />
      {#if message.streamErrorMessage}
        <p class="stream-error" role="alert">{message.streamErrorMessage}</p>
      {/if}
      {#if message.errorDetails}
        <p class="error-details">{message.errorDetails}</p>
      {/if}
      {#if showCsrfRefreshButton}
        <button type="button" class="error-recovery-btn" onclick={reloadCurrentPage}>
          Refresh and retry
        </button>
      {/if}
      {#if showRetryButton}
        <button type="button" class="error-recovery-btn" onclick={() => onRetry?.(message)}>
          Retry
        </button>
      {/if}
    </div>
  {/if}

  {#if message.role === "assistant" && !message.isError}
    <div class="bubble-actions" aria-hidden={isStreaming}>
      <button
        type="button"
        class="action-btn"
        class:action-btn--success={copyState === "success"}
        class:action-btn--error={copyState === "error"}
        disabled={isStreaming}
        onclick={() => copyToClipboard(message.messageText)}
        title={
          copyState === "success"
            ? "Copied!"
            : copyState === "error"
              ? "Copy failed"
              : "Copy message"
        }
        aria-label={
          copyState === "success"
            ? "Copied to clipboard"
            : copyState === "error"
              ? "Failed to copy"
              : "Copy message"
        }
      >
        {#if copyState === "success"}
          <svg viewBox="0 0 20 20" fill="currentColor" aria-hidden="true">
            <path
              fill-rule="evenodd"
              d="M16.704 4.153a.75.75 0 0 1 .143 1.052l-8 10.5a.75.75 0 0 1-1.127.075l-4.5-4.5a.75.75 0 0 1 1.06-1.06l3.894 3.893 7.48-9.817a.75.75 0 0 1 1.05-.143Z"
              clip-rule="evenodd"
            />
          </svg>
        {:else if copyState === "error"}
          <svg viewBox="0 0 20 20" fill="currentColor" aria-hidden="true">
            <path
              d="M6.28 5.22a.75.75 0 0 0-1.06 1.06L8.94 10l-3.72 3.72a.75.75 0 1 0 1.06 1.06L10 11.06l3.72 3.72a.75.75 0 1 0 1.06-1.06L11.06 10l3.72-3.72a.75.75 0 0 0-1.06-1.06L10 8.94 6.28 5.22Z"
            />
          </svg>
        {:else}
          <svg viewBox="0 0 20 20" fill="currentColor" aria-hidden="true">
            <path
              d="M7 3.5A1.5 1.5 0 0 1 8.5 2h3.879a1.5 1.5 0 0 1 1.06.44l3.122 3.12A1.5 1.5 0 0 1 17 6.622V12.5a1.5 1.5 0 0 1-1.5 1.5h-1v-3.379a3 3 0 0 0-.879-2.121L10.5 5.379A3 3 0 0 0 8.379 4.5H7v-1Z"
            />
            <path
              d="M4.5 6A1.5 1.5 0 0 0 3 7.5v9A1.5 1.5 0 0 0 4.5 18h7a1.5 1.5 0 0 0 1.5-1.5v-5.879a1.5 1.5 0 0 0-.44-1.06L9.44 6.439A1.5 1.5 0 0 0 8.378 6H4.5Z"
            />
          </svg>
        {/if}
      </button>
    </div>
  {/if}
</div>

<style>
  .message {
    display: flex;
    gap: var(--space-3);
    animation: fade-in-up var(--duration-normal) var(--ease-out) backwards;
  }

  .message.user {
    justify-content: flex-end;
  }

  .message.assistant {
    justify-content: flex-start;
  }

  /* Avatar */
  .avatar {
    flex-shrink: 0;
    width: 32px;
    height: 32px;
    display: flex;
    align-items: center;
    justify-content: center;
    background: var(--color-accent-subtle);
    border: 1px solid var(--color-accent-muted);
    border-radius: var(--radius-md);
    color: var(--color-accent);
  }

  .avatar svg {
    width: 18px;
    height: 18px;
  }

  /* Bubble */
  .bubble {
    position: relative;
    overflow: visible;
    max-width: 85%;
    /* Allow the flex row to shrink the bubble below its content's min-content
       width so the in-flow copy action never overflows narrow chat panels. */
    min-width: 0;
    padding: var(--space-4);
    border-radius: var(--radius-xl);
    transition: background-color var(--duration-fast) var(--ease-out);
  }

  .message.user .bubble {
    background: var(--color-accent);
    color: white;
    border-bottom-right-radius: var(--radius-sm);
    /* Cap tall pastes (stack traces, logs) so one message cannot monopolize the viewport. */
    max-height: 40vh;
    overflow-y: auto;
  }

  .message.assistant .bubble {
    background: var(--color-bg-secondary);
    border: 1px solid var(--color-border-subtle);
    border-bottom-left-radius: var(--radius-sm);
  }

  .message.error .bubble {
    background: color-mix(in srgb, var(--color-error) 10%, transparent);
    border-color: color-mix(in srgb, var(--color-error) 20%, transparent);
    color: var(--color-error);
  }

  .stream-error {
    margin: var(--space-3) 0 0;
    color: var(--color-error);
    font-size: var(--text-sm);
  }

  .error-details {
    margin: var(--space-2) 0 0;
    color: var(--color-text-secondary);
    font-size: var(--text-sm);
  }

  /* Wrap long unbroken user strings such as URLs. */
  .user-text {
    overflow-wrap: break-word;
    word-break: break-word;
  }

  /* User text */
  .user-text {
    font-size: var(--text-base);
    line-height: var(--leading-relaxed);
    margin: 0;
  }

  .error-recovery-btn {
    margin-top: var(--space-3);
    display: inline-flex;
    align-items: center;
    justify-content: center;
    border: 1px solid var(--color-border-default);
    border-radius: var(--radius-md);
    padding: var(--space-2) var(--space-3);
    background: var(--color-bg-elevated);
    color: var(--color-text-primary);
    font-size: var(--text-sm);
    font-weight: 500;
    cursor: pointer;
    transition: background-color var(--duration-fast) var(--ease-out);
  }

  .error-recovery-btn:hover {
    background: var(--color-bg-hover);
  }

  /* Keep actions visible on touch and narrow viewports where hover cannot
     reveal them. The in-flow sibling reserves its width so it cannot be
     clipped by the chat panel's overflow-x behavior. */
  .bubble-actions {
    display: block;
    align-self: flex-start;
    margin-top: var(--space-2);
    margin-left: calc(-1 * var(--space-3));
    padding-left: var(--space-3);
    opacity: 1;
    pointer-events: auto;
    transition: opacity var(--duration-fast) var(--ease-out);
  }

  /* Fine pointers retain the quieter desktop hover treatment. */
  @media (hover: hover) and (pointer: fine) and (min-width: 641px) {
    .bubble-actions {
      opacity: 0;
      pointer-events: none;
    }

    .message:hover .bubble-actions,
    .message:focus-within .bubble-actions,
    .bubble-actions:hover,
    .bubble-actions:focus-within {
      opacity: 1;
      pointer-events: auto;
    }
  }

  /* Hybrid devices keep touch actions discoverable even when their primary
     pointer also supports desktop hover. */
  @media (any-pointer: coarse) {
    .bubble-actions {
      opacity: 1;
      pointer-events: auto;
    }
  }

  /* Preserve the action slot while streaming so completion does not reflow
     the response, but do not expose a partial answer as copyable. */
  .message.streaming .bubble-actions {
    visibility: hidden;
    pointer-events: none;
  }

  .action-btn {
    display: flex;
    align-items: center;
    justify-content: center;
    width: 28px;
    height: 28px;
    background: var(--color-bg-elevated);
    border: 1px solid var(--color-border-default);
    border-radius: var(--radius-md);
    color: var(--color-text-tertiary);
    cursor: pointer;
    transition:
      color var(--duration-fast) var(--ease-out),
      background-color var(--duration-fast) var(--ease-out),
      border-color var(--duration-fast) var(--ease-out),
      transform var(--duration-fast) var(--ease-out);
  }

  .action-btn:active {
    transform: scale(0.96);
  }

  .action-btn:hover {
    color: var(--color-text-primary);
    background: var(--color-bg-hover);
  }

  .action-btn--success {
    background: var(--color-success);
    border-color: var(--color-success);
    color: white;
  }

  .action-btn--success:hover {
    background: var(--color-success);
    color: white;
  }

  .action-btn--error {
    background: var(--color-error);
    border-color: var(--color-error);
    color: white;
  }

  .action-btn--error:hover {
    background: var(--color-error);
    color: white;
  }

  .action-btn svg {
    width: 14px;
    height: 14px;
  }

  /* Tablet */
  @media (max-width: 768px) {
    .bubble {
      max-width: 88%;
    }
  }

  /* Mobile */
  @media (max-width: 640px) {
    .message {
      gap: var(--space-2);
    }

    .bubble {
      max-width: 92%;
      padding: var(--space-3);
    }

    .avatar {
      width: 28px;
      height: 28px;
    }

    .avatar svg {
      width: 16px;
      height: 16px;
    }
  }

  /* Small phones */
  @media (max-width: 380px) {
    .bubble {
      max-width: 95%;
      padding: var(--space-2) var(--space-3);
    }

    .avatar {
      width: 24px;
      height: 24px;
    }

    .avatar svg {
      width: 14px;
      height: 14px;
    }

    .user-text {
      font-size: var(--text-sm);
    }
  }
</style>
