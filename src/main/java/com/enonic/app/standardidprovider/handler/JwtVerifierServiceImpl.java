package com.enonic.app.standardidprovider.handler;

import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;

import com.enonic.xp.portal.PortalRequestAccessor;
import com.enonic.xp.security.IdProvider;

@Component(immediate = true)
public class JwtVerifierServiceImpl
    implements JwtVerifierService
{
    private final StandardProviderConfigService configurationService;

    @Activate
    public JwtVerifierServiceImpl( final @Reference StandardProviderConfigService configurationService )
    {
        this.configurationService = configurationService;
    }

    @Override
    public void verify( final Jwt jwt, final RSAPublicKey publicKey )
    {
        IdProvider idProvider = PortalRequestAccessor.get().getIdProvider();

        String idProviderKey = idProvider != null ? idProvider.getKey().toString() : null;

        long jwtAcceptLeeway = configurationService.getAutologinJwtAcceptLeewaySeconds( idProviderKey );

        long jwtLifetime = configurationService.getAutologinJwtLifetimeSeconds( idProviderKey );

        jwt.verify( publicKey, Instant.now(), Math.max( jwtAcceptLeeway, 0 ) );

        validateLifetime( jwt, jwtLifetime );
    }

    private void validateLifetime( final Jwt jwt, long jwtMaxLifetime )
    {
        final Instant issuedAt = jwt.getIssuedAt();
        final Instant expiresAt = jwt.getExpiresAt();
        if ( issuedAt == null || expiresAt == null )
        {
            throw new IllegalStateException( "Issued time and expiration time are required" );
        }
        if ( issuedAt.plus( jwtMaxLifetime, ChronoUnit.SECONDS ).isBefore( expiresAt ) )
        {
            throw new IllegalStateException(
                String.format( "Expiration time is greater than issued time by more than %d seconds", jwtMaxLifetime ) );
        }
    }

}
