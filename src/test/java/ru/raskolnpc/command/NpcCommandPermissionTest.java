package ru.raskolnpc.command;

import org.bukkit.command.Command;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.Test;
import ru.raskolnpc.guard.GuardRentService;

import static org.mockito.Mockito.*;

class NpcCommandPermissionTest {

    @Test
    void deniesNonAdminGuardHireReviewBeforeReadingPaymentJournal() {
        Plugin plugin = mock(Plugin.class);
        NpcCommandService service = mock(NpcCommandService.class);
        when(service.isGuardHiringEnabled()).thenReturn(true);
        NpcCommandMessages messages = mock(NpcCommandMessages.class);
        Player sender = mock(Player.class);
        when(sender.hasPermission("raskolnpc.admin")).thenReturn(false);

        NpcCommand commandHandler = new NpcCommand(plugin, service, messages);

        commandHandler.onCommand(sender, mock(Command.class), "raskolnpc",
                new String[]{"guard", "hire", "review"});

        verify(messages).send(sender, "general.no-permission",
                "&cУ вас нет прав на эту команду.");
        verify(service, never()).findReviewHiringPayments();
    }

    @Test
    void deniesNonAdminGuardHireResolutionBeforeChangingPaymentJournal() {
        Plugin plugin = mock(Plugin.class);
        NpcCommandService service = mock(NpcCommandService.class);
        when(service.isGuardHiringEnabled()).thenReturn(true);
        NpcCommandMessages messages = mock(NpcCommandMessages.class);
        Player sender = mock(Player.class);
        when(sender.hasPermission("raskolnpc.admin")).thenReturn(false);

        NpcCommand commandHandler = new NpcCommand(plugin, service, messages);

        commandHandler.onCommand(sender, mock(Command.class), "raskolnpc",
                new String[]{"guard", "hire", "resolve", "payment-id", "paid"});

        verify(messages).send(sender, "general.no-permission",
                "&cУ вас нет прав на эту команду.");
        verify(service, never()).resolveHiringReview(
                anyString(), anyString(), any());
    }

    @Test
    void deniesNonAdminGuardRentReviewBeforeReadingPaymentJournal() {
        Plugin plugin = mock(Plugin.class);
        NpcCommandService service = mock(NpcCommandService.class);
        NpcCommandMessages messages = mock(NpcCommandMessages.class);
        Player sender = mock(Player.class);
        when(sender.hasPermission("raskolnpc.admin")).thenReturn(false);
        GuardRentService rent = mock(GuardRentService.class);

        NpcCommand commandHandler = new NpcCommand(plugin, service, messages);
        commandHandler.setGuardRentService(rent);

        commandHandler.onCommand(sender, mock(Command.class), "raskolnpc",
                new String[]{"guard", "rent", "review"});

        verify(messages).send(sender, "general.no-permission",
                "&cУ вас нет прав на эту команду.");
        verify(rent, never()).findReviewPayments();
    }
}
