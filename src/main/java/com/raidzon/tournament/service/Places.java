package com.raidzon.tournament.service;

import java.util.List;
import java.util.Map;

/** Indian states and union territories, and the districts of those with a fixed list (elsewhere the district is typed). */
public final class Places {
    private Places() {}
    static final int MAX_DISTRICT = 60;
    public static final List<String> STATES = List.of(
        "Andaman and Nicobar Islands", "Andhra Pradesh", "Arunachal Pradesh", "Assam", "Bihar", "Chandigarh", "Chhattisgarh",
        "Dadra and Nagar Haveli and Daman and Diu", "Delhi", "Goa", "Gujarat", "Haryana", "Himachal Pradesh", "Jammu and Kashmir",
        "Jharkhand", "Karnataka", "Kerala", "Ladakh", "Lakshadweep", "Madhya Pradesh", "Maharashtra", "Manipur", "Meghalaya",
        "Mizoram", "Nagaland", "Odisha", "Puducherry", "Punjab", "Rajasthan", "Sikkim", "Tamil Nadu", "Telangana", "Tripura",
        "Uttar Pradesh", "Uttarakhand", "West Bengal");
    public static final Map<String, List<String>> DISTRICTS = Map.of("Jammu and Kashmir", List.of(
        "Anantnag", "Bandipora", "Baramulla", "Budgam", "Doda", "Ganderbal", "Jammu", "Kathua", "Kishtwar", "Kulgam",
        "Kupwara", "Poonch", "Pulwama", "Rajouri", "Ramban", "Reasi", "Samba", "Shopian", "Srinagar", "Udhampur"));

    /** Both optional (null when blank); a district needs its state. */
    public record Place(String state, String district) {}

    public static Place clean(String state, String district) {
        String s = blankToNull(state), d = blankToNull(district);
        if (s != null && !STATES.contains(s)) throw new IllegalArgumentException("Choose a state from the list.");
        if (d == null) return new Place(s, null);
        if (s == null) throw new IllegalArgumentException("Choose the state before the district.");
        if (d.length() > MAX_DISTRICT || d.codePoints().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException("Enter a district of up to " + MAX_DISTRICT + " characters.");
        var known = DISTRICTS.get(s);
        if (known == null) return new Place(s, d);
        return new Place(s, known.stream().filter(d::equalsIgnoreCase).findFirst()
            .orElseThrow(() -> new IllegalArgumentException("Choose a district from the list.")));
    }
    static String blankToNull(String value) { return value == null || value.isBlank() ? null : value.strip().replaceAll(" +", " "); }
}
