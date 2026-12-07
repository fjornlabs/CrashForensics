package com.fjornlabs.crashforensics.command;

import net.minecraft.commands.CommandSourceStack;

import java.util.function.Predicate;

/**
 * One line of /forensics help; shown only to senders who pass {@code allowed}.
 */
public record HelpEntry(String usage, String text, Predicate<CommandSourceStack> allowed) {
}
