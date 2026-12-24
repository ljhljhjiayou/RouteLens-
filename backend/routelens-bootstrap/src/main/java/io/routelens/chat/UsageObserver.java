package io.routelens.chat;

final class UsageObserver implements ProtocolObserver<UsageObserver.Flags> {
    record Flags(boolean conflict, boolean nonText) {}
    private boolean seen, conflict, nonText;

    @Override public void observe(ProtocolEvent event) {
        if (event instanceof ProtocolEvent.NonText) nonText = true;
        if (event instanceof ProtocolEvent.Usage u) {
            conflict |= seen || u.invalid();
            nonText |= u.nonText();
            seen = true;
        }
    }

    @Override public Flags snapshot() { return new Flags(conflict,nonText); }
}
