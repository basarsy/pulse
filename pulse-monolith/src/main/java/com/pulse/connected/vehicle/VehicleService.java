package com.pulse.connected.vehicle;

import com.pulse.connected.domain.ConnectivityState;

import com.pulse.connected.auth.AuthService;
import com.pulse.connected.auth.User;
import com.pulse.connected.auth.UserRepository;
import com.pulse.connected.common.exception.BadRequestException;
import com.pulse.connected.common.exception.DuplicateResourceException;
import com.pulse.connected.common.exception.ResourceNotFoundException;
import com.pulse.connected.vehicle.dto.AuthorizeUserRequest;
import com.pulse.connected.vehicle.dto.CreateVehicleRequest;
import com.pulse.connected.vehicle.dto.VehicleResponse;
import com.pulse.connected.common.FailureThrottle;
import com.pulse.connected.common.exception.ThrottledException;
import com.pulse.connected.vehicle.dto.ClaimVehicleRequest;
import com.pulse.connected.vehicle.dto.RegisteredVehicleResponse;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import com.pulse.connected.common.AuditLogService;

@Service
public class VehicleService {

    private final VehicleRepository vehicleRepository;
    private final UserRepository userRepository;
    private final AuditLogService auditLogService;
    private final FailureThrottle claimThrottle;

    public VehicleService(VehicleRepository vehicleRepository, UserRepository userRepository, AuditLogService auditLogService,
                          @Qualifier("claimThrottle") FailureThrottle claimThrottle) {
        this.vehicleRepository = vehicleRepository;
        this.userRepository = userRepository;
        this.auditLogService = auditLogService;
        this.claimThrottle = claimThrottle;
    }

    @Transactional
    public RegisteredVehicleResponse registerVehicle(CreateVehicleRequest request, User actor) {
        // Locale.ROOT: under a Turkish default locale "i" would become a dotted "İ".
        String vin = request.vin().toUpperCase(Locale.ROOT);
        if (vehicleRepository.existsByVin(vin)) {
            throw new DuplicateResourceException("Vehicle with VIN '" + request.vin() + "' already exists");
        }

        // Staff register vehicles without an owner; the owner claims the vehicle with this code.
        String claimCode = ClaimCodes.generate();
        Vehicle vehicle = Vehicle.builder()
                .vin(vin)
                .model(request.model())
                .modelYear(request.modelYear())
                .connectivityState(ConnectivityState.OFFLINE)
                .currentSoftwareVersion("1.0.0")
                .batteryOrFuelLevel(100.0)
                .odometerKm(0.0)
                .build();
        vehicle.setClaimCodeHash(ClaimCodes.hash(ClaimCodes.normalise(claimCode)));

        Vehicle saved = vehicleRepository.save(vehicle);
        auditLogService.log(actor.getId(), "VEHICLE_REGISTERED", "Vehicle", saved.getId().toString(), null);
        return new RegisteredVehicleResponse(mapToResponse(saved), claimCode);
    }

    /**
     * Gives an unowned vehicle to {@code owner} in exchange for its one-time claim code. Every
     * failure looks the same (wrong code, unknown VIN, already claimed) so the endpoint cannot be
     * used to find out which VINs exist, and repeated failures lock the user out for a while.
     */
    @Transactional
    public VehicleResponse claimVehicle(ClaimVehicleRequest request, User owner) {
        String throttleKey = owner.getId().toString();
        // Counted up front, so parallel guesses from one user can't all get in before any is counted.
        claimThrottle.attempt(throttleKey).ifPresent(retryAfter -> {
            throw new ThrottledException("Too many failed claim attempts. Try again later.", retryAfter);
        });

        // The row lock makes two simultaneous claims of one vehicle run one after the other: the
        // second sees the cleared hash and fails.
        Vehicle vehicle = vehicleRepository.findByVinForUpdate(request.vin().strip().toUpperCase(Locale.ROOT)).orElse(null);
        String submittedHash = ClaimCodes.hash(ClaimCodes.normalise(request.claimCode()));
        if (vehicle == null || vehicle.getOwner() != null || vehicle.getClaimCodeHash() == null || !MessageDigest.isEqual(
                vehicle.getClaimCodeHash().getBytes(StandardCharsets.UTF_8),
                submittedHash.getBytes(StandardCharsets.UTF_8))) {
            throw new BadRequestException("Invalid VIN or claim code");
        }

        vehicle.setOwner(owner);
        vehicle.setClaimCodeHash(null);
        Vehicle saved = vehicleRepository.save(vehicle);
        claimThrottle.reset(throttleKey);
        auditLogService.log(owner.getId(), "VEHICLE_CLAIMED", "Vehicle", saved.getId().toString(), null);
        return mapToResponse(saved);
    }

    @Transactional(readOnly = true)
    public VehicleResponse getVehicleById(UUID vehicleId) {
        Vehicle vehicle = vehicleRepository.findById(vehicleId)
                .orElseThrow(() -> new ResourceNotFoundException("Vehicle not found with ID: " + vehicleId));
        return mapToResponse(vehicle);
    }

    @Transactional(readOnly = true)
    public List<VehicleResponse> getMyVehicles(UUID userId) {
        List<Vehicle> vehicles = vehicleRepository.findAllAccessibleByUserId(userId);
        return vehicles.stream().map(this::mapToResponse).collect(Collectors.toList());
    }

    @Transactional(readOnly = true)
    public List<VehicleResponse> getAllFleetVehicles() {
        return vehicleRepository.findAll().stream()
                .map(this::mapToResponse)
                .collect(Collectors.toList());
    }

    @Transactional
    public VehicleResponse authorizeFamilyMember(UUID vehicleId, AuthorizeUserRequest request) {
        Vehicle vehicle = vehicleRepository.findById(vehicleId)
                .orElseThrow(() -> new ResourceNotFoundException("Vehicle not found with ID: " + vehicleId));

        User familyUser = userRepository.findByEmail(AuthService.normaliseEmail(request.userEmail()))
                .orElseThrow(() -> new ResourceNotFoundException("User not found with email: " + request.userEmail()));

        if (vehicle.getOwner() != null && vehicle.getOwner().getId().equals(familyUser.getId())) {
            throw new BadRequestException("User is already the owner of this vehicle");
        }

        vehicle.getAuthorizedUsers().add(familyUser);
        Vehicle updated = vehicleRepository.save(vehicle);
        
        UUID actorId = vehicle.getOwner() != null ? vehicle.getOwner().getId() : null;
        auditLogService.log(actorId, "VEHICLE_AUTHORIZED", "Vehicle", vehicleId.toString(), Map.of("authorizedUserEmail", request.userEmail()));
        
        return mapToResponse(updated);
    }

    public VehicleResponse mapToResponse(Vehicle vehicle) {
        return new VehicleResponse(
                vehicle.getId(),
                vehicle.getVin(),
                vehicle.getModel(),
                vehicle.getModelYear(),
                vehicle.getOwner() != null ? vehicle.getOwner().getId() : null,
                vehicle.getOwner() != null ? vehicle.getOwner().getEmail() : null,
                vehicle.getAuthorizedUsers().stream().map(User::getId).collect(Collectors.toSet()),
                vehicle.getConnectivityState(),
                vehicle.getCurrentSoftwareVersion(),
                vehicle.getLastSeenAt(),
                vehicle.getBatteryOrFuelLevel(),
                vehicle.getOdometerKm(),
                vehicle.getLastLat(),
                vehicle.getLastLng(),
                vehicle.getCreatedAt());
    }
}
