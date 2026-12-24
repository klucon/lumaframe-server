<!-- SPDX-License-Identifier: AGPL-3.0-or-later · Copyright (C) 2026 Ondřej Klučka -->
<!-- Series season selection (library and video on demand): a drop-down list, seasons from the newest. -->
<script>
  let { label, options, value, disabled = false, onchange } = $props()
</script>

<label class="season-select">
  <span class="muted small">{label}</span>
  <select {value} {disabled} onchange={(e) => onchange(e.currentTarget.value)}>
    {#each options as option (option.value)}
      <option value={option.value}>{option.label}</option>
    {/each}
  </select>
</label>
