package com.shobhit.Network_lab;

/**
 * D1: passes join / leave / chat to the dashboard's events feed.
 *
 * The EventBus only carries events of users connected to THIS pod
 * (other pods' chat arrives through SNS/SQS and never touches this bus),
 * so every event is published exactly once, by its own pod.
 */
public class DashboardSubscriber implements EventSubscriber {

    private final DashboardEvents events;

    public DashboardSubscriber(DashboardEvents events) {
        this.events = events;
    }

    @Override
    public void onEvent(ChatEvent event) {
        Message m = event.getMessage();
        if (m == null || m.getType() == null) return;
        String user = m.getSender();

        switch (m.getType()) {
            case JOIN -> events.person("join", user, user + " joined");
            case LEAVE -> events.person("leave", user, user + " left");
            case CHAT -> {
                // Only chat for everyone; a message aimed at one person stays private.
                if (m.getTarget() == null) {
                    events.chat(user, m.getContent());
                }
            }
            default -> {
                // SESSION_ENDED (not a real leave), file messages, etc.: not for the feed.
            }
        }
    }
}