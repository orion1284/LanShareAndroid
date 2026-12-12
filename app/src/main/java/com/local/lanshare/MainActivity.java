private void startPeerCleanup() {
    executor.execute(() -> {
        while (running) {
            try {
                Thread.sleep(3000);
                long now = System.currentTimeMillis();
                int before = peers.size();
                peers.entrySet().removeIf(entry -> now - entry.getValue().lastSeen > 6000);
                if (peers.size() != before) {
                    refreshPeersUI();
                }
            } catch (InterruptedException ignored) {
                break;
            }
        }
    });
}
