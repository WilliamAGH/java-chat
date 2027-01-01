// Types a component import for the lanes that cannot read `.svelte` files: oxlint and plain
// `tsc`. `tsconfig.svelte.json` leaves this file out, so a missing component is an error there.
declare module "*.svelte" {
  import type { Component } from "svelte";

  const component: Component<Record<string, unknown>>;
  export default component;
}
