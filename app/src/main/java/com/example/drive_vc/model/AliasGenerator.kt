package com.example.drive_vc.model

import java.util.Random

object AliasGenerator {

    private val ADJECTIVES = listOf(
        "Blue", "Red", "Golden", "Silver", "Shadow", "Crimson", "Amber", "Swift",
        "Cosmic", "Neon", "Thunder", "Iron", "Phantom", "Wild", "Solar", "Vibrant",
        "Mystic", "Electric", "Storm", "Frost", "Granite", "Alpha", "Omega"
    )

    private val ANIMALS = listOf(
        "Fox", "Hawk", "Bear", "Wolf", "Eagle", "Panther", "Falcon", "Tiger",
        "Lynx", "Raven", "Cobra", "Viper", "Bison", "Stallion", "Jaguar", "Condor",
        "Cheetah", "Grizzly", "Osprey", "Mustang", "Puma", "Apex"
    )

    fun generateAlias(): String {
        val random = Random()
        val adj = ADJECTIVES[random.nextInt(ADJECTIVES.size)]
        val animal = ANIMALS[random.nextInt(ANIMALS.size)]
        val number = random.nextInt(90) + 10
        return "$adj $animal $number"
    }

    fun generateAlias(seed: Long): String {
        val random = Random(seed)
        val adj = ADJECTIVES[random.nextInt(ADJECTIVES.size)]
        val animal = ANIMALS[random.nextInt(ANIMALS.size)]
        val number = random.nextInt(90) + 10
        return "$adj $animal $number"
    }
}
