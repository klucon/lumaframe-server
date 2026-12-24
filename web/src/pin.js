// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Ondřej Klučka
// The PIN mask: where the browser does not know -webkit-text-security (Firefox), the field is a password – otherwise the PIN would be readable.
export const pinType = typeof CSS !== 'undefined' && CSS.supports?.('-webkit-text-security', 'disc') ? 'text' : 'password'
