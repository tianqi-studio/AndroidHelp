package hub

import (
	"androidhelp-server/internal/proto"
)

// handleScreenCodecConfig 处理 0x02 SCREEN_CODEC_CONFIG（SPS/PPS），缓存并转发给投屏订阅者。
func (h *Hub) handleScreenCodecConfig(c *deviceConn, f proto.Frame) {
	streamID := int(f.ChannelID)
	cfgBytes := append([]byte(nil), f.Payload...)
	h.mu.Lock()
	d, ok := h.devices[c.deviceID]
	if !ok || d.conn != c {
		h.mu.Unlock()
		return
	}
	s := d.screen
	if s == nil || !s.Running || s.StreamID != streamID {
		h.mu.Unlock()
		return
	}
	s.ConfigBytes = cfgBytes
	s.KeyframeAU = nil // 新配置到来后旧关键帧失效
	subs := make([]*Console, 0, len(d.screenSubs))
	for cc := range d.screenSubs {
		subs = append(subs, cc)
	}
	h.mu.Unlock()
	if len(subs) == 0 {
		return
	}
	pkt := encodeConsoleConfigPacket(streamID, cfgBytes)
	for _, cc := range subs {
		cc.sendScreenBinary(pkt)
	}
}

// handleScreenFrame 处理 0x01 SCREEN_FRAME（ptsUs + H.264 Annex-B AU），缓存关键帧并转发给投屏订阅者。
func (h *Hub) handleScreenFrame(c *deviceConn, f proto.Frame) {
	streamID := int(f.ChannelID)
	ptsUs, au, ok := proto.ScreenFramePayload(f.Payload)
	if !ok {
		return
	}
	h.mu.Lock()
	d, exists := h.devices[c.deviceID]
	if !exists || d.conn != c {
		h.mu.Unlock()
		return
	}
	s := d.screen
	if s == nil || !s.Running || s.StreamID != streamID {
		h.mu.Unlock()
		return
	}
	if f.Flags&proto.FlagKeyFrame != 0 {
		s.KeyframeFlags = f.Flags
		s.KeyframePtsUs = ptsUs
		s.KeyframeAU = append([]byte(nil), au...)
	}
	subs := make([]*Console, 0, len(d.screenSubs))
	for cc := range d.screenSubs {
		subs = append(subs, cc)
	}
	h.mu.Unlock()
	if len(subs) == 0 {
		return
	}
	pkt := encodeConsoleFramePacket(streamID, f.Flags, ptsUs, au)
	for _, cc := range subs {
		cc.sendScreenBinary(pkt)
	}
}
