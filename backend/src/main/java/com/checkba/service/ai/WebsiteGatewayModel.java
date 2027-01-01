// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

/**
 * Marker for model transports bound to our website AI gateway (China site or international firm gateway).
 * Callers inspect the model instance used to send a request rather than re-querying account state on error (dev-board#3172).
 */
public interface WebsiteGatewayModel {
}
